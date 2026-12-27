package app.lianxu.independent

import android.animation.ValueAnimator
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.PathMeasure
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/** Static-mode test seam: avoids infinite frame clocks so Compose waitForIdle never stalls. */
internal object StarMapMotionConfig {
    @Volatile var forceStaticForTest: Boolean = false
    /** Test's animator duration scale can be 0; this seam lets tests exercise the real animated path. */
    @Volatile var forceMotionForTest: Boolean = false
    @Volatile var fixedPhaseMs: Long = 900L
}

// Realistic obsidian deep-space & astronomical spectral palette
private val SpaceObsidianTop = Color(0xFF030610)
private val SpaceObsidianMid = Color(0xFF070E22)
private val SpaceObsidianDeep = Color(0xFF0B1630)
private val SpaceObsidianEnd = Color(0xFF040713)

private val SpectralGold = Color(0xFFFFD692)      // Golden giant (Capella)
private val SpectralTeal = Color(0xFF98E6DE)      // Soft emission nebula aquamarine
private val SpectralBlue = Color(0xFFA2CCFF)      // Blue-white Vega / Rigel
private val SpectralRose = Color(0xFFF4B2C6)      // Dusty rose-gold Antares
private val SpectralSilver = Color(0xFFD2DCF2)    // Legacy neutral starlight

private val StarChampagne = Color(0xFFF9E4B7)
private val StarPortalCyan = Color(0xFF9EE0FF)
private val StarInk = Color(0xFFFAF7F0)
private val StarMuted = Color(0xFFB8CAE8)

private val StarTextShadow = Shadow(color = Color(0xE6000000), offset = Offset(0f, 2f), blurRadius = 12f)
private val StarGoldGlowShadow = Shadow(color = Color(0x88FFE0A2), offset = Offset.Zero, blurRadius = 12f)

private fun starCategoryColor(category: MemoryCategory): Color = when (category) {
    MemoryCategory.EXPERIENCE_MEMORY -> SpectralGold
    MemoryCategory.PREFERENCE_BOUNDARY -> SpectralTeal
    MemoryCategory.STATE_FACT -> SpectralBlue
    MemoryCategory.COMMITMENT_OPEN -> SpectralRose
    else -> SpectralSilver
}

private fun pageNebulaColors(page: StarMapPage, memoryById: Map<String, StoredMemory>): Pair<Color, Color> {
    val dominant = page.stars.mapNotNull { memoryById[it.memoryId]?.category }
        .groupingBy { it }.eachCount().maxByOrNull { it.value }?.key
    return when (dominant) {
        MemoryCategory.EXPERIENCE_MEMORY -> Color(0xFFFFDA9E) to Color(0xFF78A2F5)
        MemoryCategory.PREFERENCE_BOUNDARY -> Color(0xFFB0ECE6) to Color(0xFF609EF2)
        MemoryCategory.STATE_FACT -> Color(0xFFBAD9FF) to Color(0xFF70C4E0)
        MemoryCategory.COMMITMENT_OPEN -> Color(0xFFF8C2D4) to Color(0xFF947CEC)
        else -> Color(0xFFCCC0FF) to Color(0xFF6698F5)
    }
}

private fun pageHeroWhisper(page: StarMapPage, memoryById: Map<String, StoredMemory>, query: String = ""): String {
    val q = query.trim()
    val pageMemories = page.stars.mapNotNull { memoryById[it.memoryId] }
    if (q.isNotEmpty()) {
        val hit = pageMemories.firstOrNull { it.text.contains(q, ignoreCase = true) }
        if (hit != null) return "“${hit.text.replace('\n', ' ').trim()}”"
    }
    val hero = pageMemories.firstOrNull { it.core } ?: pageMemories.firstOrNull()
    return hero?.text?.replace('\n', ' ')?.trim()?.let { "“$it”" }.orEmpty()
}

private fun starHashValue(value: String): Int {
    var h = 0x811c9dc5.toInt()
    for (c in value) {
        h = h xor c.code
        h *= 0x01000193
    }
    return h
}

private fun starHashUnit(value: String): Float = ((starHashValue(value) and 0x7fffffff) % 10000) / 10000f

@Composable private fun rememberStarMapMotion(): Boolean {
    val scale = rememberCoroutineScope().coroutineContext[MotionDurationScale]?.scaleFactor
    val systemEnabled = scale?.let { it > 0f } ?: ValueAnimator.areAnimatorsEnabled()
    return when {
        StarMapMotionConfig.forceStaticForTest -> false
        StarMapMotionConfig.forceMotionForTest -> true
        else -> systemEnabled
    }
}

@Composable private fun rememberStarMapPhase(motion: Boolean): Float {
    return if (motion) {
        val transition = rememberInfiniteTransition(label = "星图流转")
        transition.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable<Float>(tween(22000, easing = LinearEasing), RepeatMode.Restart),
            label = "星图相位"
        ).value
    } else {
        (StarMapMotionConfig.fixedPhaseMs % 22000L).toFloat() / 22000f
    }
}

/** Realistic optical star: incandescent pure-white pinpoint core + inverse-square bloom + tapered gradient diffraction spikes. */
private fun DrawScope.drawOpticalStar(
    center: Offset,
    sizePx: Float,
    color: Color,
    hero: Boolean,
    brightness: Float
) {
    if (brightness <= 0.02f || sizePx <= 0.3f) return
    val b = brightness.coerceIn(0f, 1.35f)
    // 1. Wide whisper-faint atmospheric scatter halo
    val outerR = sizePx * (if (hero) 5.6f else 4.1f)
    drawCircle(
        brush = Brush.radialGradient(
            0f to color.copy(alpha = (.34f * b).coerceIn(0f, 1f)),
            0.30f to color.copy(alpha = (.13f * b).coerceIn(0f, 1f)),
            0.68f to color.copy(alpha = (.03f * b).coerceIn(0f, 1f)),
            1f to Color.Transparent,
            center = center,
            radius = outerR
        ),
        radius = outerR,
        center = center
    )
    // 2. Bright inner stellar corona
    val midR = sizePx * (if (hero) 2.25f else 1.75f)
    drawCircle(
        brush = Brush.radialGradient(
            0f to Color.White.copy(alpha = (.96f * b).coerceIn(0f, 1f)),
            0.32f to color.copy(alpha = (.68f * b).coerceIn(0f, 1f)),
            0.76f to color.copy(alpha = (.14f * b).coerceIn(0f, 1f)),
            1f to Color.Transparent,
            center = center,
            radius = midR
        ),
        radius = midR,
        center = center
    )
    // 3. Tapered optical telescope diffraction spikes (razor-thin gradient rays, never chunky cartoon triangles)
    if (sizePx >= 1.5f) {
        val spikeLen = sizePx * (if (hero) 4.1f else 2.45f)
        val spikeW = (if (hero) 1.05f else 0.68f).dp.toPx().coerceAtMost(sizePx * .35f)
        drawDiffractionSpike(center, 0f, spikeLen, spikeW, color, b * .94f)
        drawDiffractionSpike(center, 90f, spikeLen, spikeW, color, b * .94f)
        if (hero) {
            drawDiffractionSpike(center, 45f, spikeLen * .55f, spikeW * .62f, color, b * .56f)
            drawDiffractionSpike(center, -45f, spikeLen * .55f, spikeW * .62f, color, b * .56f)
        }
    }
    // 4. Tiny incandescent white-hot stellar core
    val coreR = (sizePx * (if (hero) .46f else .38f)).coerceAtLeast(.9.dp.toPx())
    drawCircle(Color.White.copy(alpha = (.98f * b).coerceIn(0f, 1f)), coreR, center)
}

private fun DrawScope.drawDiffractionSpike(
    center: Offset,
    angleDeg: Float,
    halfLen: Float,
    halfWidth: Float,
    color: Color,
    alpha: Float
) {
    val a = alpha.coerceIn(0f, 1f)
    rotate(angleDeg, center) {
        val brush = Brush.linearGradient(
            0f to Color.Transparent,
            0.34f to color.copy(alpha = .24f * a),
            0.47f to Color(0xFFFFFDF8).copy(alpha = .85f * a),
            0.50f to Color.White.copy(alpha = .98f * a),
            0.53f to Color(0xFFFFFDF8).copy(alpha = .85f * a),
            0.66f to color.copy(alpha = .24f * a),
            1f to Color.Transparent,
            start = Offset(center.x - halfLen, center.y),
            end = Offset(center.x + halfLen, center.y)
        )
        val path = Path().apply {
            moveTo(center.x - halfLen, center.y)
            quadraticTo(center.x, center.y - halfWidth, center.x + halfLen, center.y)
            quadraticTo(center.x, center.y + halfWidth, center.x - halfLen, center.y)
            close()
        }
        drawPath(path, brush)
    }
}

/** Paints a realistic 3D-tilted logarithmic spiral galaxy directly onto transparent space (zero edges/boxes). */
private fun DrawScope.drawSpiralGalaxy(
    center: Offset,
    scaleR: Float,
    coreColor: Color,
    armColor: Color,
    tiltDeg: Float,
    squashY: Float,
    spinRad: Float,
    seed: Int,
    active: Boolean,
    stepCount: Int
) {
    if (scaleR <= 2f) return
    val ambR = scaleR * 1.45f
    drawCircle(
        brush = Brush.radialGradient(
            0f to coreColor.copy(alpha = if (active) .34f else .24f),
            0.40f to armColor.copy(alpha = if (active) .15f else .10f),
            0.78f to armColor.copy(alpha = .025f),
            1f to Color.Transparent,
            center = center,
            radius = ambR
        ),
        radius = ambR,
        center = center
    )

    if (active) {
        val retR = scaleR * .95f
        val topLeft = Offset(center.x - retR, center.y - retR)
        val arcSize = Size(retR * 2f, retR * 2f)
        rotate((spinRad * 57.2958f) * 0.45f, center) {
            for (q in 0 until 4) {
                drawArc(
                    color = StarChampagne.copy(alpha = .24f),
                    startAngle = q * 90f + 18f,
                    sweepAngle = 50f,
                    useCenter = false,
                    topLeft = topLeft,
                    size = arcSize,
                    style = Stroke(.7.dp.toPx(), cap = StrokeCap.Round)
                )
            }
        }
    }

    translate(center.x, center.y) {
        rotate(tiltDeg, Offset.Zero) {
            scale(scaleX = 1f, scaleY = squashY, pivot = Offset.Zero) {
                for (arm in 0 until 2) {
                    val baseA = arm * PI.toFloat() + spinRad
                    for (step in 0 until stepCount) {
                        val t = step.toFloat() / (stepCount - 1).coerceAtLeast(1)
                        val theta = baseA + t * 3.8f
                        val rad = t.pow(0.86f) * scaleR * .92f
                        val px = cos(theta) * rad
                        val py = sin(theta) * rad
                        val cloudR = scaleR * (.11f + (1f - t) * .13f)
                        val cloudAlpha = (1f - t * .80f) * (if (active) .16f else .12f)
                        val tint = if (step % 3 == 0) coreColor else armColor
                        drawCircle(
                            brush = Brush.radialGradient(
                                listOf(tint.copy(alpha = cloudAlpha), Color.Transparent),
                                center = Offset(px, py),
                                radius = cloudR
                            ),
                            radius = cloudR,
                            center = Offset(px, py)
                        )
                        val j1 = starHashUnit("gx-$seed-$arm-$step") - .5f
                        val j2 = starHashUnit("gy-$seed-$arm-$step") - .5f
                        val sr = (.45f + (1f - t) * .72f).dp.toPx()
                        val sa = .28f + (1f - t) * .54f
                        val starTint = if (step % 2 == 0) Color(0xFFFFFAEE) else armColor
                        drawCircle(
                            starTint.copy(alpha = sa.coerceIn(0f, 1f)),
                            sr,
                            Offset(px + j1 * cloudR * 1.1f, py + j2 * cloudR * 1.1f)
                        )
                    }
                }
                val nucR = scaleR * .35f
                drawCircle(
                    brush = Brush.radialGradient(
                        0f to Color(0xFFFFFDF6).copy(alpha = if (active) .96f else .86f),
                        0.24f to coreColor.copy(alpha = if (active) .72f else .56f),
                        0.60f to armColor.copy(alpha = .16f),
                        1f to Color.Transparent,
                        center = Offset.Zero,
                        radius = nucR
                    ),
                    radius = nucR,
                    center = Offset.Zero
                )
            }
        }
    }
}

@Composable internal fun MemoryStarMapEntryCard(state: VectorBackfillState?, onOpen: () -> Unit) {
    val dark = MaterialTheme.colorScheme.surface.luminance() < 0.5f
    fun tone(light: Long, night: Long) = Color(if (dark) night else light)
    val paper = tone(0xFFFBF8F2, 0xFF231F1B)
    val ink = tone(0xFF2D261F, 0xFFEFE7DC)
    val muted = tone(0xFF6E6355, 0xFFA19586)
    val line = tone(0xFFE4DACB, 0xFF342E28)
    val ready = state?.configured == true && state.indexed >= 3
    val badgeText = if (ready) "${vectorCount(state.indexed)} 颗星" else "满 3 条解锁"
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = paper,
        contentColor = ink,
        border = BorderStroke(.5.dp, line),
        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp))
            .clickable(role = Role.Button, onClick = onOpen)
            .testTag("memory-starmap-entry")
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Canvas(
                Modifier.size(38.dp).clip(RoundedCornerShape(11.dp))
                    .background(Brush.linearGradient(listOf(SpaceObsidianTop, SpaceObsidianDeep, SpaceObsidianEnd)))
                    .border(.5.dp, StarChampagne.copy(alpha = .24f), RoundedCornerShape(11.dp))
            ) {
                val w = size.width
                val h = size.height
                drawSpiralGalaxy(
                    center = Offset(w * .52f, h * .52f),
                    scaleR = w * .34f,
                    coreColor = SpectralGold,
                    armColor = SpectralBlue,
                    tiltDeg = -22f,
                    squashY = .48f,
                    spinRad = .6f,
                    seed = 7,
                    active = false,
                    stepCount = 12
                )
                drawOpticalStar(Offset(w * .34f, h * .34f), 2.4.dp.toPx(), SpectralGold, hero = true, brightness = 1.05f)
                drawOpticalStar(Offset(w * .74f, h * .64f), 1.6.dp.toPx(), SpectralTeal, hero = false, brightness = .92f)
                drawOpticalStar(Offset(w * .68f, h * .28f), 1.4.dp.toPx(), SpectralRose, hero = false, brightness = .88f)
            }
            Text("记忆星图", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, color = ink, fontWeight = FontWeight.SemiBold)
            Text(
                badgeText,
                style = MaterialTheme.typography.bodySmall,
                color = muted,
                maxLines = 1,
            )
            Text("›", style = MaterialTheme.typography.titleLarge, color = muted)
        }
    }
}

/** Non-recomposition view holder kept per character inside MemoryExperience across detail round-trips. */
internal class StarMapViewState(
    var orient: StarQuat? = null,
    var skyOrient: StarQuat = IDENTITY_STAR_QUAT,
    var enteredRole: String? = null,
)

private fun filterPageMemories(
    page: StarMapPage,
    memoryById: Map<String, StoredMemory>,
    filterByMemories: Boolean,
): StarMapPage {
    if (!filterByMemories) return page
    val kept = page.stars.filter { it.memoryId in memoryById }
    val unchanged = kept.size == page.stars.size && kept.none { s ->
        s.neighborIds.any { it !in memoryById } || (s.bridge != null && s.bridge.targetMemoryId !in memoryById)
    }
    if (unchanged) return page
    return page.copy(
        stars = kept.map { s ->
            val cleanNb = if (s.neighborIds.any { it !in memoryById }) s.neighborIds.filter { it in memoryById } else s.neighborIds
            val cleanBr = s.bridge?.takeIf { it.targetMemoryId in memoryById }
            if (cleanNb === s.neighborIds && cleanBr === s.bridge) s else s.copy(neighborIds = cleanNb, bridge = cleanBr)
        }
    )
}

private fun filterBookMemories(
    book: StarMapBook,
    memoryById: Map<String, StoredMemory>,
    filterByMemories: Boolean,
): StarMapBook {
    if (!filterByMemories) return book
    val filteredPages = book.pages.map { filterPageMemories(it, memoryById, true) }
    val unchanged = filteredPages.indices.all { filteredPages[it] === book.pages[it] }
    return if (unchanged) book else book.copy(pages = filteredPages)
}

private data class StarMapFlight(
    val fromPage: Int,
    val toPage: Int,
    val departingPage: StarMapPage,
    val arrivingPage: StarMapPage,
    val targetStarId: String?,
    val fromSelectedId: String?,
    val dirX: Float,
    val dirY: Float,
    val fromOrient: StarQuat,
    val toOrient: StarQuat,
    val startSkyOrient: StarQuat,
    val travelDist: Float,
    val arrivingSpiral: List<SpiralDot>,
)

@Composable internal fun MemoryStarMapScreen(
    vm: AppState,
    friend: Friend,
    memories: List<StoredMemory>,
    state: StarMapUiState,
    pageIndex: Int,
    onPageChange: (Int) -> Unit,
    onLocatePage: (Int) -> Unit,
    selectedId: String?,
    onSelectedIdChange: (String?) -> Unit,
    directoryOpen: Boolean,
    onDirectoryOpenChange: (Boolean) -> Unit,
    onOpenDetail: (StoredMemory) -> Unit,
    onGotoVectors: () -> Unit,
    onGotoConfig: () -> Unit,
    onBack: () -> Unit,
    viewState: StarMapViewState? = null,
) {
    val motion = rememberStarMapMotion()
    val ambientPhase = rememberStarMapPhase(motion)
    val scope = rememberCoroutineScope()
    val selectionProgress = remember { Animatable(1f) }
    var activeFlight by remember { mutableStateOf<StarMapFlight?>(null) }
    var flightJob by remember { mutableStateOf<Job?>(null) }
    val flightProgress = remember { Animatable(0f) }
    var stageSize by remember { mutableStateOf(IntSize.Zero) }
    var orient by remember(friend.id, motion) {
        mutableStateOf(viewState?.orient ?: if (motion) INITIAL_STAR_ORIENT else IDENTITY_STAR_QUAT)
    }
    var skyOrient by remember(friend.id) { mutableStateOf(viewState?.skyOrient ?: IDENTITY_STAR_QUAT) }
    var angVelX by remember { mutableFloatStateOf(0f) }
    var angVelY by remember(motion) { mutableFloatStateOf(if (motion) STAR_IDLE_DRIFT_RAD else 0f) }
    var dragging by remember { mutableStateOf(false) }
    var enteredRole by remember(friend.id) { mutableStateOf(viewState?.enteredRole) }
    val entranceProgress = remember(friend.id) {
        Animatable(if (motion && enteredRole != friend.id) 0f else 1f)
    }

    fun updateOrient(next: StarQuat) {
        orient = next
        viewState?.orient = next
    }

    fun updateSkyOrient(next: StarQuat) {
        skyOrient = next
        viewState?.skyOrient = next
    }

    LaunchedEffect(motion) {
        if (!motion) return@LaunchedEffect
        var prevNanos = 0L
        while (true) {
            withFrameNanos { now ->
                val dt = if (prevNanos == 0L) 1f else ((now - prevNanos) / 16_666_667f).coerceIn(0.25f, 2.5f)
                prevNanos = now
                if (!dragging && activeFlight == null) {
                    updateOrient(applyTrackballDelta(orient, angVelY * dt, angVelX * dt))
                    updateSkyOrient(
                        applyTrackballDelta(
                            skyOrient,
                            angVelY * dt * STAR_SKY_PARALLAX,
                            angVelX * dt * STAR_SKY_PARALLAX,
                        )
                    )
                    val decay = 0.95f.pow(dt)
                    angVelY = angVelY * decay + STAR_IDLE_DRIFT_RAD * (1f - decay)
                    angVelX *= decay
                }
            }
        }
    }

    LaunchedEffect(selectedId, motion) {
        if (selectedId != null && motion) {
            selectionProgress.snapTo(0f)
            selectionProgress.animateTo(1f, tween(680, easing = FastOutSlowInEasing))
        } else selectionProgress.snapTo(1f)
    }

    val rawBook = state.book
    val memoryById = remember(memories) { memories.associateBy { it.id } }
    val filterByMemories = memories.isNotEmpty()
    val book = remember(rawBook, memoryById, filterByMemories) {
        rawBook?.let { filterBookMemories(it, memoryById, filterByMemories) }
    }
    val latestBook by rememberUpdatedState(book)
    val pages = book?.pages.orEmpty()
    val safePageIndex = pageIndex.coerceIn(0, maxOf(0, pages.lastIndex))
    val page = pages.getOrNull(safePageIndex)
    val selectedStar = page?.stars?.firstOrNull { it.memoryId == selectedId }
    val selectedMemory = selectedId?.let { id -> memoryById[id] }

    LaunchedEffect(friend.id, book != null, motion) {
        if (book != null) {
            if (enteredRole != friend.id) {
                if (motion) {
                    entranceProgress.snapTo(0f)
                    entranceProgress.animateTo(1f, tween(550, easing = FastOutSlowInEasing))
                } else {
                    entranceProgress.snapTo(1f)
                }
                enteredRole = friend.id
                viewState?.enteredRole = friend.id
            } else if (!motion) {
                entranceProgress.snapTo(1f)
            }
        }
    }

    LaunchedEffect(rawBook) {
        val fl = activeFlight ?: return@LaunchedEffect
        val pagesNow = rawBook?.pages.orEmpty()
        if (pagesNow.isEmpty() || fl.fromPage !in pagesNow.indices || fl.toPage !in pagesNow.indices) {
            flightJob?.cancel()
            flightJob = null
            activeFlight = null
            flightProgress.snapTo(0f)
        }
    }

    fun travelToPage(targetPage: Int, targetStarId: String? = null, fromPos: Offset? = null) {
        if (pages.isEmpty()) return
        val clamped = targetPage.coerceIn(0, pages.lastIndex)
        if (clamped == safePageIndex) {
            if (targetStarId != null) onSelectedIdChange(targetStarId)
            return
        }
        if (!motion) {
            flightJob?.cancel()
            flightJob = null
            activeFlight = null
            if (targetStarId != null) {
                onLocatePage(clamped)
                onSelectedIdChange(targetStarId)
            } else {
                onPageChange(clamped)
            }
            return
        }
        if (activeFlight != null) return
        val w = stageSize.width.toFloat().coerceAtLeast(380f)
        val h = stageSize.height.toFloat().coerceAtLeast(480f)
        val cx = w * 0.5f
        val cy = h * 0.49f
        val (dirX, dirY) = if (fromPos != null) {
            val vx = fromPos.x - cx
            val vy = fromPos.y - cy
            val mag = hypot(vx, vy)
            if (mag < 12f) 1f to 0f else (vx / mag) to (vy / mag)
        } else if (clamped > safePageIndex) {
            1f to 0f
        } else {
            -1f to 0f
        }
        val travelDist = maxOf(w * 1.18f, 420f)
        val flight = StarMapFlight(
            fromPage = safePageIndex,
            toPage = clamped,
            departingPage = pages[safePageIndex],
            arrivingPage = pages[clamped],
            targetStarId = targetStarId,
            fromSelectedId = selectedId,
            dirX = dirX,
            dirY = dirY,
            fromOrient = orient,
            toOrient = ARRIVE_STAR_ORIENT,
            startSkyOrient = skyOrient,
            travelDist = travelDist,
            arrivingSpiral = makeSpiralDots(clamped * 101 + 37, 18),
        )
        activeFlight = flight
        angVelX = 0f
        angVelY = 0f
        flightJob = scope.launch {
            try {
                flightProgress.snapTo(0f)
                // Strictly LinearEasing: S-curve easing comes solely from easeInOutQuart/speedInOutQuart.
                flightProgress.animateTo(1f, tween(960, easing = LinearEasing))
                updateSkyOrient(flightSkyOrientation(flight.startSkyOrient, flight.dirX, flight.dirY, 1f))
                updateOrient(flight.toOrient)
                angVelY = STAR_IDLE_DRIFT_RAD
                angVelX = 0f
                val landPages = latestBook?.pages.orEmpty()
                if (landPages.isNotEmpty()) {
                    if (flight.targetStarId != null) {
                        val foundPage = landPages.indexOfFirst { p -> p.stars.any { it.memoryId == flight.targetStarId } }
                        if (foundPage >= 0) {
                            onLocatePage(foundPage)
                            onSelectedIdChange(flight.targetStarId)
                        } else {
                            onPageChange(flight.toPage.coerceIn(0, landPages.lastIndex))
                            onSelectedIdChange(null)
                        }
                    } else {
                        onPageChange(flight.toPage.coerceIn(0, landPages.lastIndex))
                        onSelectedIdChange(null)
                    }
                }
            } finally {
                if (activeFlight === flight) {
                    activeFlight = null
                    flightJob = null
                    flightProgress.snapTo(0f)
                }
            }
        }
    }

    LaunchedEffect(book, selectedId, pageIndex, memories) {
        val currentBook = book ?: return@LaunchedEffect
        if (selectedId != null && memories.none { it.id == selectedId }) {
            onSelectedIdChange(null)
            return@LaunchedEffect
        }
        if (activeFlight != null) return@LaunchedEffect
        if (pageIndex !in currentBook.pages.indices) {
            onLocatePage(currentBook.pages.lastIndex.coerceAtLeast(0))
            return@LaunchedEffect
        }
        if (selectedId != null && currentBook.pages[safePageIndex].stars.none { it.memoryId == selectedId }) {
            val target = currentBook.pages.indexOfFirst { p -> p.stars.any { it.memoryId == selectedId } }
            if (target >= 0) onLocatePage(target) else onSelectedIdChange(null)
        }
    }

    val showDirectory = directoryOpen && book != null && pages.isNotEmpty()
    val flying = activeFlight != null

    Box(Modifier.fillMaxSize().background(SpaceObsidianTop).testTag("memory-starmap")) {
        StarMapDeepSpaceBackdrop(
            bandAngleDeg = if (showDirectory) 26f else -28f,
            phase = ambientPhase,
            motion = motion,
            seed = if (showDirectory) 73 else 17,
            modifier = Modifier.matchParentSize()
        )
        when {
            state.role != friend.id || state.loading && book == null -> {
                Column(Modifier.fillMaxSize()) {
                    StarMapTopBar(friend.name, null, null, onBack, onDirectoryOpenChange)
                    StarMapStatusCard(
                        title = "正在点亮星穹…",
                        subtitle = "",
                        tag = "starmap-loading",
                        ambientPhase = ambientPhase,
                        motion = motion,
                        loadingMode = true
                    )
                }
            }
            !state.configured -> {
                Column(Modifier.fillMaxSize()) {
                    StarMapTopBar(friend.name, null, null, onBack, onDirectoryOpenChange)
                    StarMapStatusCard(
                        title = "尚未配置向量模型",
                        subtitle = "配置向量模型并完成建档后，就能把回忆绘成星图。",
                        tag = "starmap-unconfigured",
                        ambientPhase = ambientPhase,
                        motion = motion,
                        actionLabel = "前往配置向量模型 ›",
                        actionTag = "starmap-goto-config",
                        onAction = onGotoConfig
                    )
                }
            }
            book == null -> {
                Column(Modifier.fillMaxSize()) {
                    StarMapTopBar(friend.name, null, null, onBack, onDirectoryOpenChange)
                    StarMapStatusCard(
                        title = "至少建档 3 条回忆即可点亮记忆星图（当前 ${state.indexedCount} 条）",
                        subtitle = if (state.error.isNotBlank()) state.error else "回到向量建档页补建后，再回来看看这片星穹。",
                        tag = "starmap-insufficient",
                        ambientPhase = ambientPhase,
                        motion = motion,
                        actionLabel = "返回向量建档",
                        actionTag = "starmap-goto-vectors",
                        onAction = onGotoVectors
                    )
                }
            }
            else -> {
                val activeBook = requireNotNull(book)
                val currentPage = page ?: activeBook.pages.first()
                Column(Modifier.fillMaxSize()) {
                    StarMapTopBar(
                        friendName = friend.name,
                        page = currentPage,
                        pageCount = activeBook.pages.size,
                        onBack = onBack,
                        onDirectory = onDirectoryOpenChange
                    )
                    Box(Modifier.fillMaxWidth().weight(1f)) {
                        StarMap3DCanvasArea(
                            pages = activeBook.pages,
                            pageIndex = safePageIndex,
                            memoryById = memoryById,
                            filterByMemories = filterByMemories,
                            selectedId = if (flying) null else selectedId,
                            selectedStar = if (flying) null else selectedStar,
                            orient = orient,
                            skyOrient = skyOrient,
                            flight = activeFlight,
                            flightProgress = flightProgress.value,
                            entranceProgress = entranceProgress.value,
                            motion = motion,
                            ambientPhase = ambientPhase,
                            selectionProgress = selectionProgress.value,
                            onSizeChanged = { stageSize = it },
                            onDragStateChange = { dragging = it },
                            onRotateDelta = { dxRad, dyRad, setVelocity ->
                                updateOrient(applyTrackballDelta(orient, dxRad, dyRad))
                                updateSkyOrient(applyTrackballDelta(skyOrient, dxRad * STAR_SKY_PARALLAX, dyRad * STAR_SKY_PARALLAX))
                                if (setVelocity) {
                                    angVelY = dxRad * 0.85f
                                    angVelX = dyRad * 0.85f
                                }
                            },
                            onStopVelocity = {
                                angVelX = 0f
                                angVelY = 0f
                            },
                            onSelectedIdChange = onSelectedIdChange,
                            onFlyToPage = { target, star, fromPos -> travelToPage(target, star, fromPos) }
                        )
                        activeFlight?.let { fl ->
                            val destTitle = fl.arrivingPage.title
                            Text(
                                "✦ 正在飞往「$destTitle」…",
                                Modifier.align(Alignment.TopCenter).padding(top = 12.dp),
                                color = StarChampagne,
                                style = MaterialTheme.typography.labelMedium.copy(
                                    letterSpacing = 1.2.sp,
                                    shadow = StarGoldGlowShadow
                                )
                            )
                        }
                    }
                    // Completely borderless bottom night-sky veil + floating memory inscription & pager
                    Column(
                        Modifier.fillMaxWidth()
                            .background(
                                Brush.verticalGradient(
                                    0f to Color.Transparent,
                                    0.24f to Color(0xB8030610),
                                    0.72f to Color(0xEE030610),
                                    1f to Color(0xFC030610)
                                )
                            )
                            .padding(horizontal = 18.dp)
                            .padding(top = 14.dp, bottom = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        if (!flying && selectedStar != null && selectedMemory != null) {
                            StarMapFloatingInscription(
                                memory = selectedMemory,
                                neighborCount = selectedStar.neighborIds.size,
                                onClose = { onSelectedIdChange(null) },
                                onOpenDetail = { onOpenDetail(selectedMemory) }
                            )
                        }
                        StarMapBorderlessPager(
                            pageIndex = safePageIndex,
                            pageCount = pages.size,
                            onPrev = { if (safePageIndex > 0) travelToPage(safePageIndex - 1) },
                            onNext = { if (safePageIndex < pages.lastIndex) travelToPage(safePageIndex + 1) },
                            onDirectory = { onDirectoryOpenChange(true) }
                        )
                    }
                }
            }
        }
        if (showDirectory) {
            val overlayBook = requireNotNull(book)
            StarMapDirectoryOverlay(
                book = overlayBook,
                memoryById = memoryById,
                currentPage = safePageIndex,
                ambientPhase = ambientPhase,
                motion = motion,
                onClose = { onDirectoryOpenChange(false) },
                onChoose = { index ->
                    onDirectoryOpenChange(false)
                    travelToPage(index)
                }
            )
        }
    }
}

/** Authentic deep-space Milky Way canvas: midnight obsidian sky + diagonal galactic dust clouds + dark dust rift + 160 depth-layered stars. */
@Composable private fun StarMapDeepSpaceBackdrop(
    bandAngleDeg: Float,
    phase: Float,
    motion: Boolean,
    seed: Int,
    modifier: Modifier = Modifier
) {
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        drawRect(
            Brush.linearGradient(
                colors = listOf(SpaceObsidianTop, SpaceObsidianMid, SpaceObsidianDeep, SpaceObsidianEnd),
                start = Offset.Zero,
                end = Offset(w * .36f, h)
            )
        )
        // Diagonal Milky Way gaseous cloud band + subtle dark dust rift
        translate(w * .52f, h * .44f) {
            rotate(bandAngleDeg, Offset.Zero) {
                scale(1.6f, 0.44f, Offset.Zero) {
                    val mwR = w * .58f
                    drawCircle(
                        Brush.radialGradient(
                            0f to Color(0xFF5C84E0).copy(alpha = .18f),
                            0.48f to Color(0xFF425EB8).copy(alpha = .10f),
                            1f to Color.Transparent,
                            center = Offset.Zero,
                            radius = mwR
                        ),
                        radius = mwR,
                        center = Offset.Zero
                    )
                }
                translate(w * .08f, -h * .02f) {
                    scale(1.2f, 0.34f, Offset.Zero) {
                        val coreR = w * .38f
                        drawCircle(
                            Brush.radialGradient(
                                0f to Color(0xFFFFD498).copy(alpha = .12f),
                                0.52f to Color(0xFFB686D4).copy(alpha = .07f),
                                1f to Color.Transparent,
                                center = Offset.Zero,
                                radius = coreR
                            ),
                            radius = coreR,
                            center = Offset.Zero
                        )
                    }
                }
                scale(1.45f, 0.12f, Offset.Zero) {
                    val riftR = w * .44f
                    drawCircle(
                        Brush.radialGradient(
                            0f to Color(0xFF03050E).copy(alpha = .40f),
                            0.70f to Color(0xFF03050E).copy(alpha = .14f),
                            1f to Color.Transparent,
                            center = Offset.Zero,
                            radius = riftR
                        ),
                        radius = riftR,
                        center = Offset.Zero
                    )
                }
            }
        }
        // Dense far micro-stars concentrated naturally along the sky + Milky Way spine
        val rad = bandAngleDeg * (PI / 180.0).toFloat()
        val cosA = cos(rad)
        val sinA = sin(rad)
        for (i in 0 until 90) {
            val h1 = starHashUnit("mw-x-$seed-$i")
            val h2 = starHashUnit("mw-y-$seed-$i")
            val h3 = starHashUnit("mw-r-$seed-$i")
            val lx = (h1 - .5f) * w * 1.4f
            val ly = ((h2 + h3) * .5f - .5f) * h * .38f
            val sx = w * .52f + lx * cosA - ly * sinA
            val sy = h * .44f + lx * sinA + ly * cosA
            val r = (.35f + h3.pow(2.8f) * 1.0f).dp.toPx()
            val tw = if (motion) .30f + .55f * (.5f + .5f * sin(2 * PI * (phase * 2.2f + i * .073f)).toFloat()) else .62f
            val col = if (i % 5 == 0) Color(0xFFFFE8C4) else Color(0xFFD8E8FF)
            drawCircle(col.copy(alpha = (.80f * tw).coerceIn(0f, 1f)), r, Offset(sx, sy))
        }
        for (i in 0 until 72) {
            val sx = starHashUnit("bg-x-$seed-$i") * w
            val sy = starHashUnit("bg-y-$seed-$i") * h
            val h3 = starHashUnit("bg-r-$seed-$i")
            val r = (.35f + h3.pow(2.5f) * .95f).dp.toPx()
            val tw = if (motion) .18f + .44f * (.5f + .5f * sin(2 * PI * (phase * 1.8f + i * .11f)).toFloat()) else .48f
            val col = if (i % 4 == 0) Color(0xFFFFE4BC) else Color(0xFFCDE1FF)
            drawCircle(col.copy(alpha = tw.coerceIn(0f, 1f)), r, Offset(sx, sy))
        }
    }
}

@Composable private fun StarMapTopBar(
    friendName: String,
    page: StarMapPage?,
    pageCount: Int?,
    onBack: () -> Unit,
    onDirectory: (Boolean) -> Unit
) {
    Row(
        Modifier.fillMaxWidth()
            .background(Brush.verticalGradient(listOf(Color(0xCC030610), Color(0x40030610), Color.Transparent)))
            .padding(horizontal = 12.dp, vertical = 8.dp)
            .testTag("starmap-topbar"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Box(
            Modifier.size(40.dp).clip(CircleShape)
                .clickable(role = Role.Button, onClick = onBack)
                .testTag("back")
                .semantics { contentDescription = "返回" },
            contentAlignment = Alignment.Center
        ) {
            Text(
                "‹",
                color = StarInk.copy(alpha = .90f),
                fontSize = 28.sp,
                lineHeight = 28.sp,
                style = MaterialTheme.typography.titleLarge.copy(shadow = StarTextShadow),
                modifier = Modifier.offset(y = (-1).dp)
            )
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    "记忆星图",
                    color = StarInk,
                    style = MaterialTheme.typography.titleMedium.copy(
                        letterSpacing = 0.6.sp,
                        shadow = StarTextShadow
                    ),
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1
                )
                if (page != null) {
                    Text(
                        "· ${page.title}",
                        Modifier.weight(1f, fill = false).testTag("starmap-page-title"),
                        color = StarChampagne.copy(alpha = .88f),
                        style = MaterialTheme.typography.bodySmall.copy(shadow = StarTextShadow),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    friendName,
                    color = StarMuted.copy(alpha = .66f),
                    style = MaterialTheme.typography.labelSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (page != null) {
                    Text("·", color = StarMuted.copy(alpha = .40f), style = MaterialTheme.typography.labelSmall)
                    Text(
                        "本页 ${page.stars.size} 颗星",
                        Modifier.testTag("starmap-page-count"),
                        color = StarMuted.copy(alpha = .66f),
                        style = MaterialTheme.typography.labelSmall,
                        maxLines = 1
                    )
                }
            }
        }
        if (pageCount != null) {
            Box(
                Modifier.clip(RoundedCornerShape(50))
                    .clickable(role = Role.Button) { onDirectory(true) }
                    .testTag("starmap-directory-toggle")
                    .padding(horizontal = 8.dp, vertical = 8.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    "✦ 星域目录 (${pageCount}页)",
                    color = StarChampagne.copy(alpha = .92f),
                    style = MaterialTheme.typography.labelMedium.copy(
                        letterSpacing = 0.4.sp,
                        shadow = StarGoldGlowShadow
                    ),
                    fontWeight = FontWeight.Medium,
                    maxLines = 1
                )
            }
        }
    }
}

private fun quadPoint(start: Offset, control: Offset, end: Offset, t: Float): Offset {
    val u = 1f - t
    return Offset(
        u * u * start.x + 2f * u * t * control.x + t * t * end.x,
        u * u * start.y + 2f * u * t * control.y + t * t * end.y
    )
}

@Composable private fun StarMap3DCanvasArea(
    pages: List<StarMapPage>,
    pageIndex: Int,
    memoryById: Map<String, StoredMemory>,
    filterByMemories: Boolean,
    selectedId: String?,
    selectedStar: StarMapStar?,
    orient: StarQuat,
    skyOrient: StarQuat,
    flight: StarMapFlight?,
    flightProgress: Float,
    entranceProgress: Float,
    motion: Boolean,
    ambientPhase: Float,
    selectionProgress: Float,
    onSizeChanged: (IntSize) -> Unit,
    onDragStateChange: (Boolean) -> Unit,
    onRotateDelta: (Float, Float, Boolean) -> Unit,
    onStopVelocity: () -> Unit,
    onSelectedIdChange: (String?) -> Unit,
    onFlyToPage: (Int, String?, Offset?) -> Unit,
) {
    if (pages.isEmpty()) return
    val density = LocalDensity.current
    val safeFlight = flight?.takeIf { it.fromPage in pages.indices && it.toPage in pages.indices }
    val depPage = remember(safeFlight?.departingPage, memoryById, filterByMemories) {
        safeFlight?.let { filterPageMemories(it.departingPage, memoryById, filterByMemories) }
    }
    val arrPage = remember(safeFlight?.arrivingPage, memoryById, filterByMemories) {
        safeFlight?.let { filterPageMemories(it.arrivingPage, memoryById, filterByMemories) }
    }
    val anchorPage = (safeFlight?.fromPage ?: pageIndex).coerceIn(0, pages.lastIndex)
    val currentPage = pages[anchorPage]
    var areaSize by remember { mutableStateOf(IntSize.Zero) }
    val skyDust = remember { makeSkyDust(52) }
    val streaks = remember { makeSlipStreaks(26) }
    val markerHalf = with(density) { 6.dp.toPx() }
    val minStagePx = with(density) { 160.dp.toPx() }
    val portalPadX = with(density) { 66.dp.toPx() }
    val portalPadTop = with(density) { 44.dp.toPx() }
    val portalPadBottom = with(density) { 46.dp.toPx() }

    val width = areaSize.width.toFloat().coerceAtLeast(1f)
    val height = areaSize.height.toFloat().coerceAtLeast(1f)
    val centerX = width * 0.5f
    val centerY = height * 0.49f
    val radius = min(width, height) * 0.36f
    val camDist = radius * 2.55f
    val fov = radius * 2.45f
    val tinyCanvas = width < minStagePx || height < minStagePx

    val rawT = if (safeFlight != null) flightProgress.coerceIn(0f, 1f) else 0f
    val fEase = if (safeFlight != null) easeInOutQuart(rawT) else 0f
    val fSpeed = if (safeFlight != null) speedInOutQuart(rawT) else 0f
    val activeSkyOrient = if (safeFlight != null) {
        flightSkyOrientation(safeFlight.startSkyOrient, safeFlight.dirX, safeFlight.dirY, fEase)
    } else {
        skyOrient
    }
    val bloom = if (safeFlight == null) entranceProgress.coerceIn(0f, 1f) else 1f
    val bloomRadius = radius * (0.78f + 0.22f * bloom)

    val excludedPages = remember(safeFlight, anchorPage) {
        if (safeFlight != null) setOf(safeFlight.fromPage, safeFlight.toPage) else setOf(anchorPage)
    }
    val activeBridge = if (safeFlight == null) selectedStar?.bridge?.takeIf { it.targetPageIndex in pages.indices && it.targetPageIndex != anchorPage } else null
    val bgSlots = remember(pages, anchorPage, excludedPages, activeBridge?.targetPageIndex) {
        selectBackgroundGalaxies(pages, anchorPage, excludedPages, activeBridge?.targetPageIndex, MAX_BACKGROUND_GALAXIES)
    }
    val placedBg = remember(areaSize, bgSlots, activeSkyOrient, radius, camDist, fov, centerX, centerY, density.density) {
        if (areaSize == IntSize.Zero) emptyList()
        else projectBackgroundGalaxies(bgSlots, activeSkyOrient, radius, camDist, fov, centerX, centerY, density.density)
    }

    val currentProjected = remember(areaSize, currentPage, orient, bloomRadius, camDist, fov, centerX, centerY, safeFlight) {
        if (areaSize == IntSize.Zero || safeFlight != null) emptyList()
        else projectForegroundSphere(currentPage.stars, orient, bloomRadius, camDist, fov, centerX, centerY)
    }
    val projectedFrontToBack = remember(currentProjected) {
        currentProjected.sortedBy { it.proj.depth }
    }
    val selectedProj = remember(currentProjected, selectedId) {
        selectedId?.let { id -> currentProjected.firstOrNull { it.star.memoryId == id }?.proj }
    }
    val bridgedBg = remember(placedBg, activeBridge) {
        activeBridge?.let { br -> placedBg.firstOrNull { it.slot.pageIndex == br.targetPageIndex } }
    }
    val bridgeEndpoint = remember(bridgedBg, activeBridge, width, height, portalPadX, portalPadTop, portalPadBottom) {
        if (activeBridge == null) null
        else if (bridgedBg != null) {
            Offset(
                bridgedBg.drawX.coerceIn(portalPadX, (width - portalPadX).coerceAtLeast(portalPadX)),
                bridgedBg.drawY.coerceIn(portalPadTop, (height - portalPadBottom).coerceAtLeast(portalPadTop)),
            )
        } else {
            Offset(width * 0.76f, height * 0.22f)
        }
    }

    val labeledBg = remember(placedBg, tinyCanvas, safeFlight, width, height, radius, centerX, centerY, bridgeEndpoint, density.density) {
        if (tinyCanvas || safeFlight != null) emptyList()
        else selectLabeledBackgroundGalaxies(placedBg, width, height, radius, centerX, centerY, bridgeEndpoint, 96f * density.density)
    }

    val latestFrontToBack by rememberUpdatedState(projectedFrontToBack)
    val latestPlacedBg by rememberUpdatedState(placedBg)
    val latestBridge by rememberUpdatedState(activeBridge)
    val latestFlight by rememberUpdatedState(safeFlight)
    val latestOnDragStateChange by rememberUpdatedState(onDragStateChange)
    val latestOnRotateDelta by rememberUpdatedState(onRotateDelta)
    val latestOnStopVelocity by rememberUpdatedState(onStopVelocity)
    val latestOnSelectedIdChange by rememberUpdatedState(onSelectedIdChange)
    val latestOnFlyToPage by rememberUpdatedState(onFlyToPage)

    Box(
        Modifier.fillMaxSize().testTag("starmap-star-canvas")
            .onSizeChanged {
                areaSize = it
                onSizeChanged(it)
            }
            .pointerInput(pages.size, anchorPage, safeFlight != null) {
                val hitStarRadius = 28.dp.toPx()
                awaitEachGesture {
                    val minDim = min(size.width, size.height).coerceAtLeast(1).toFloat()
                    val radPerPx = 3.1f / minDim
                    val down = awaitFirstDown(requireUnconsumed = false)
                    if (down.isConsumed || latestFlight != null) return@awaitEachGesture
                    latestOnStopVelocity()
                    var lastPos = down.position
                    var totalDx = 0f
                    var totalDy = 0f
                    var dragging = false
                    var liftedCleanly = false
                    var consumedByChild = false
                    try {
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            if (!change.pressed) {
                                lastPos = change.position
                                liftedCleanly = true
                                consumedByChild = consumedByChild || change.isConsumed
                                break
                            }
                            if (change.isConsumed && !dragging) {
                                consumedByChild = true
                            }
                            val dx = change.position.x - lastPos.x
                            val dy = change.position.y - lastPos.y
                            lastPos = change.position
                            totalDx += dx
                            totalDy += dy
                            if (!dragging && hypot(totalDx, totalDy) > viewConfiguration.touchSlop) {
                                dragging = true
                                latestOnDragStateChange(true)
                            }
                            if (dragging) {
                                change.consume()
                                latestOnRotateDelta(dx * radPerPx, dy * radPerPx, true)
                            }
                        }
                    } finally {
                        if (dragging) latestOnDragStateChange(false)
                    }
                    if (!dragging && liftedCleanly && !consumedByChild && latestFlight == null) {
                        val starHit = latestFrontToBack.firstOrNull { item ->
                            hypot(item.proj.sx - lastPos.x, item.proj.sy - lastPos.y) <= hitStarRadius
                        }
                        if (starHit != null) {
                            latestOnSelectedIdChange(starHit.star.memoryId)
                        } else {
                            val bgHit = latestPlacedBg.asReversed().firstOrNull { g ->
                                g.vis > 0.35f &&
                                    g.drawX in 12f..(size.width - 12f) &&
                                    g.drawY in 12f..(size.height - 12f) &&
                                    hypot(g.drawX - lastPos.x, g.drawY - lastPos.y) <= maxOf(26.dp.toPx(), g.sizePx)
                            }
                            if (bgHit != null) {
                                val targetStar = latestBridge?.takeIf { it.targetPageIndex == bgHit.slot.pageIndex }?.targetMemoryId
                                latestOnFlyToPage(bgHit.slot.pageIndex, targetStar, Offset(bgHit.drawX, bgHit.drawY))
                            } else {
                                latestOnSelectedIdChange(null)
                            }
                        }
                    }
                }
            }
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val w = size.width
            val h = size.height
            // 1. Subtle ambient sphere nebula glow
            drawCircle(
                Brush.radialGradient(
                    0f to Color(0xFF385E9E).copy(alpha = 0.18f),
                    0.55f to Color(0xFF182A50).copy(alpha = 0.08f),
                    1f to Color.Transparent,
                    center = Offset(centerX, centerY),
                    radius = (radius * 1.45f).coerceAtLeast(16f),
                ),
                radius = (radius * 1.45f).coerceAtLeast(16f),
                center = Offset(centerX, centerY),
            )
            // 2. 52 deep-space dust motes rotating smoothly with activeSkyOrient
            for (d in skyDust) {
                val r = qRotateVec(activeSkyOrient, StarVec3(d.x, d.y, d.z))
                val p = projectSphere3D(r.x, r.y, r.z, radius * 2.2f, camDist * 1.45f, fov, centerX, centerY) ?: continue
                drawCircle(Color(0xFFD2E0F8).copy(alpha = d.a), d.r.dp.toPx() * 0.72f, Offset(p.sx, p.sy))
            }
            // 3. Real other pages rendered as muted miniature tilted spiral galaxies on the 360-degree dome
            val spinDeg = if (motion) ambientPhase * 360f * 0.08f else 0f
            for (item in placedBg) {
                if (item.drawX < -80f || item.drawX > w + 80f || item.drawY < -80f || item.drawY > h + 80f) continue
                val (_, armColor) = pageNebulaColors(pages[item.slot.pageIndex], memoryById)
                drawMiniSpiralGalaxy(
                    cx = item.drawX,
                    cy = item.drawY,
                    rPx = item.sizePx,
                    tiltDeg = item.slot.tilt + spinDeg,
                    tint = armColor,
                    spiral = item.slot.spiral,
                    alpha = item.vis,
                    isBridged = item.slot.isBridged && safeFlight == null,
                )
            }
            // 4. Directional slipstream streaks driven strictly by analytical velocity fSpeed
            if (safeFlight != null && fSpeed > 0.02f) {
                drawSlipstreamStreaks(
                    streaks = streaks,
                    dirX = safeFlight.dirX,
                    dirY = safeFlight.dirY,
                    streakOffset = fEase * safeFlight.travelDist * 1.45f,
                    fSpeed = fSpeed,
                )
            }
            // 5. Seamless single-shot departing & arriving 3D spheres during flight, or live idle sphere
            if (safeFlight != null) {
                val d = safeFlight.travelDist
                val depX = -safeFlight.dirX * d * fEase
                val depY = -safeFlight.dirY * d * fEase
                val depScale = 1f + 0.36f * fEase
                val depOpacity = (1f - (fEase * 1.45f).pow(1.8f)).coerceIn(0f, 1f)
                drawRing3D(safeFlight.fromOrient, radius * depScale * 1.04f, camDist, fov, centerX, centerY, 0.22f, 0.08f, 0.16f * depOpacity, false, depX, depY)
                drawRing3D(safeFlight.fromOrient, radius * depScale * 1.04f, camDist, fov, centerX, centerY, 1.38f, -0.35f, 0.09f * depOpacity, true, depX, depY)
                val depProjected = projectForegroundSphere((depPage ?: pages[safeFlight.fromPage]).stars, safeFlight.fromOrient, radius * depScale, camDist, fov, centerX, centerY, depX, depY)
                drawProjectedSphere(depProjected, memoryById, safeFlight.fromSelectedId, depScale, depOpacity, ambientPhase, motion, ::starCategoryColor, ::starHashUnit) { c, sz, col, hero, br ->
                    drawOpticalStar(c, sz, col, hero, br)
                }

                val rem = 1f - fEase
                val arrX = safeFlight.dirX * d * rem
                val arrY = safeFlight.dirY * d * rem
                val arrScale = 0.24f + 0.76f * fEase
                val arrOpacity = (fEase * 1.25f - 0.08f).coerceAtLeast(0f).pow(0.9f).coerceIn(0f, 1f)
                if (fEase < 0.55f) {
                    val (_, arrTint) = pageNebulaColors(arrPage ?: pages[safeFlight.toPage], memoryById)
                    drawMiniSpiralGalaxy(
                        cx = centerX + arrX,
                        cy = centerY + arrY,
                        rPx = (26f + 34f * fEase) * density.density,
                        tiltDeg = 18f,
                        tint = arrTint,
                        spiral = safeFlight.arrivingSpiral,
                        alpha = (1f - fEase / 0.55f) * 0.9f,
                        isBridged = true,
                    )
                }
                drawRing3D(safeFlight.toOrient, radius * arrScale * 1.04f, camDist, fov, centerX, centerY, 0.22f, 0.08f, 0.16f * arrOpacity, false, arrX, arrY)
                drawRing3D(safeFlight.toOrient, radius * arrScale * 1.04f, camDist, fov, centerX, centerY, 1.38f, -0.35f, 0.09f * arrOpacity, true, arrX, arrY)
                val arrProjected = projectForegroundSphere((arrPage ?: pages[safeFlight.toPage]).stars, safeFlight.toOrient, radius * arrScale, camDist, fov, centerX, centerY, arrX, arrY)
                drawProjectedSphere(arrProjected, memoryById, safeFlight.targetStarId, arrScale, arrOpacity, ambientPhase, motion, ::starCategoryColor, ::starHashUnit) { c, sz, col, hero, br ->
                    drawOpticalStar(c, sz, col, hero, br)
                }
            } else {
                drawRing3D(orient, bloomRadius * 1.04f, camDist, fov, centerX, centerY, 0.22f, 0.08f, 0.16f * bloom, false)
                drawRing3D(orient, bloomRadius * 1.04f, camDist, fov, centerX, centerY, 1.38f, -0.35f, 0.09f * bloom, true)
                drawProjectedSphere(currentProjected, memoryById, selectedId, bloom, bloom, ambientPhase, motion, ::starCategoryColor, ::starHashUnit) { c, sz, col, hero, br ->
                    drawOpticalStar(c, sz, col, hero, br)
                }
                if (selectedProj != null && bridgeEndpoint != null) {
                    drawBridgePortalBeam(Offset(selectedProj.sx, selectedProj.sy), bridgeEndpoint, ambientPhase, motion, selectionProgress)
                }
            }
        }

        // Restraint single-line labels under top 2-3 clearest front-hemisphere non-bridged galaxies
        if (!tinyCanvas && safeFlight == null) {
            val edgePad = with(density) { 10.dp.toPx() }
            val labelW = with(density) { 110.dp.toPx() }
            val labelH = with(density) { 26.dp.toPx() }
            labeledBg.forEach { placed ->
                val slot = placed.slot
                val showRight = placed.drawX >= centerX || slot.pageIndex > anchorPage
                val labelText = if (showRight) "${slot.title} ›" else "‹ ${slot.title}"
                val lx = (placed.drawX - labelW * 0.5f).coerceIn(edgePad, (width - labelW - edgePad).coerceAtLeast(edgePad))
                val ly = (placed.drawY + placed.sizePx * 0.62f + with(density) { 4.dp.toPx() })
                    .coerceIn(with(density) { 6.dp.toPx() }, (height - labelH - with(density) { 6.dp.toPx() }).coerceAtLeast(with(density) { 6.dp.toPx() }))
                Box(
                    Modifier.offset { IntOffset(lx.roundToInt(), ly.roundToInt()) }
                        .width(110.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .clickable(role = Role.Button) {
                            onFlyToPage(slot.pageIndex, null, Offset(placed.drawX, placed.drawY))
                        }
                        .padding(horizontal = 4.dp, vertical = 2.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        labelText,
                        color = StarInk.copy(alpha = (0.58f * placed.vis).coerceIn(0.32f, 0.78f)),
                        fontSize = 10.5.sp,
                        lineHeight = 14.sp,
                        style = MaterialTheme.typography.labelSmall.copy(shadow = StarTextShadow),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.Center,
                    )
                }
            }
        }

        // Floating cyan portal capsule at the end of the cross-galaxy bridge beam
        if (!tinyCanvas && safeFlight == null && activeBridge != null && selectedProj != null && bridgeEndpoint != null) {
            BridgePortalCapsule(
                label = activeBridge.targetTitle,
                anchor = bridgeEndpoint,
                stageWidth = width,
                stageHeight = height,
                onClick = { onFlyToPage(activeBridge.targetPageIndex, activeBridge.targetMemoryId, bridgeEndpoint) },
            )
        }

        // Exact semantic star nodes following live 3D projection coordinates
        if (areaSize != IntSize.Zero && safeFlight == null) {
            currentProjected.forEach { item ->
                Box(
                    Modifier.offset {
                        IntOffset((item.proj.sx - markerHalf).roundToInt(), (item.proj.sy - markerHalf).roundToInt())
                    }.size(12.dp).testTag("starmap-star-${item.star.memoryId}")
                        .semantics {
                            contentDescription = "星芒 ${item.star.memoryId}"
                            role = Role.Button
                            onClick(label = "选中星芒") {
                                onSelectedIdChange(item.star.memoryId)
                                true
                            }
                        }
                )
            }
        }
    }
}

private fun selectLabeledBackgroundGalaxies(
    placedBg: List<PlacedBackgroundGalaxy>,
    width: Float,
    height: Float,
    radius: Float,
    centerX: Float,
    centerY: Float,
    bridgeEndpoint: Offset? = null,
    bridgeClearancePx: Float = 0f,
): List<PlacedBackgroundGalaxy> {
    val candidates = placedBg.filter {
        !it.slot.isBridged &&
            it.depth < 0.08f &&
            it.drawX in 24f..(width - 24f) &&
            it.drawY in 20f..(height - 32f) &&
            (bridgeEndpoint == null || hypot(it.drawX - bridgeEndpoint.x, it.drawY - bridgeEndpoint.y) >= bridgeClearancePx)
    }.sortedWith(
        compareByDescending<PlacedBackgroundGalaxy> { it.slot.isNeighbor }
            .thenBy { it.depth }
    )
    val picked = mutableListOf<PlacedBackgroundGalaxy>()
    val minSpacing = (radius * 0.42f).coerceAtLeast(80f)
    for (c in candidates) {
        if (picked.size >= 3) break
        if (c.slot.isNeighbor || picked.none { hypot(it.drawX - c.drawX, it.drawY - c.drawY) < minSpacing }) {
            if (c.slot.isNeighbor || hypot(c.drawX - centerX, c.drawY - centerY) > radius * 0.48f) {
                picked += c
            }
        }
    }
    return picked
}

@Composable private fun BridgePortalCapsule(
    label: String,
    anchor: Offset,
    stageWidth: Float,
    stageHeight: Float,
    onClick: () -> Unit,
) {
    val density = LocalDensity.current
    var pillSize by remember { mutableStateOf(IntSize.Zero) }
    val minX = with(density) { 10.dp.toPx() }
    val minY = with(density) { 10.dp.toPx() }
    val offsetY = with(density) { 26.dp.toPx() }
    val w = if (pillSize.width > 0) pillSize.width.toFloat() else with(density) { 96.dp.toPx() }
    val h = if (pillSize.height > 0) pillSize.height.toFloat() else with(density) { 30.dp.toPx() }
    val x = (anchor.x - w * 0.5f).coerceIn(minX, (stageWidth - w - minX).coerceAtLeast(minX))
    val y = (anchor.y + offsetY - h * 0.5f).coerceIn(minY, (stageHeight - h - minY).coerceAtLeast(minY))

    Surface(
        modifier = Modifier
            .offset { IntOffset(x.roundToInt(), y.roundToInt()) }
            .onSizeChanged { pillSize = it }
            .clip(CircleShape)
            .clickable(role = Role.Button, onClick = onClick)
            .testTag("starmap-bridge-portal"),
        shape = CircleShape,
        color = Color(0xC7091426),
        border = BorderStroke(0.8.dp, Color(0x8584D6F5)),
    ) {
        Row(
            Modifier.padding(start = 8.dp, end = 10.dp, top = 5.dp, bottom = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Canvas(Modifier.size(10.dp)) {
                val c = Offset(size.width * 0.5f, size.height * 0.5f)
                drawCircle(
                    Brush.radialGradient(
                        0f to Color(0xFF72D6FF).copy(alpha = 0.85f),
                        1f to Color.Transparent,
                        center = c,
                        radius = size.width * 0.5f,
                    ),
                    radius = size.width * 0.5f,
                    center = c,
                )
                drawCircle(Color.White, 2.8.dp.toPx(), c)
            }
            Text(
                label,
                Modifier.widthIn(max = 112.dp),
                color = Color(0xFFE2F7FF),
                fontSize = 11.5.sp,
                lineHeight = 14.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                "›",
                color = Color(0xFF8CD9FF),
                fontSize = 13.sp,
                lineHeight = 13.sp,
            )
        }
    }
}

/** Completely borderless floating starlight inscription over the seamless cosmic bottom veil. */
@Composable private fun StarMapFloatingInscription(
    memory: StoredMemory,
    neighborCount: Int,
    onClose: () -> Unit,
    onOpenDetail: () -> Unit
) {
    val color = starCategoryColor(memory.category)
    Column(
        Modifier.fillMaxWidth().testTag("starmap-preview-card"),
        verticalArrangement = Arrangement.spacedBy(7.dp)
    ) {
        // Razor-thin optical light beam with glowing spectral starlight pip in center
        Canvas(Modifier.fillMaxWidth().height(10.dp)) {
            val cy = size.height * .5f
            val cx = size.width * .5f
            drawLine(
                Brush.horizontalGradient(listOf(Color.Transparent, StarChampagne.copy(alpha = .24f), Color.Transparent)),
                Offset(0f, cy),
                Offset(size.width, cy),
                strokeWidth = .8.dp.toPx()
            )
            drawCircle(
                Brush.radialGradient(listOf(color.copy(alpha = .75f), Color.Transparent), Offset(cx, cy), 8.dp.toPx()),
                8.dp.toPx(),
                Offset(cx, cy)
            )
            drawCircle(Color.White, 2.2.dp.toPx(), Offset(cx, cy))
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                Modifier.weight(1f).clip(RoundedCornerShape(8.dp))
                    .clickable(role = Role.Button, onClick = onOpenDetail)
                    .padding(vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    memory.category.label,
                    color = StarInk.copy(alpha = .88f),
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1
                )
                if (memory.core) {
                    Text("·", color = StarMuted.copy(alpha = .40f), style = MaterialTheme.typography.labelSmall)
                    Text(
                        "✧ 核心主星",
                        color = StarChampagne.copy(alpha = .92f),
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1
                    )
                }
                Text("·", color = StarMuted.copy(alpha = .40f), style = MaterialTheme.typography.labelSmall)
                Text(
                    memoryUiDate(memory.evidence.firstOrNull()?.sourceAt ?: memory.createdAt),
                    Modifier.weight(1f),
                    color = StarMuted.copy(alpha = .66f),
                    style = MaterialTheme.typography.labelSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Box(
                Modifier.size(28.dp).clip(CircleShape)
                    .clickable(role = Role.Button, onClick = onClose)
                    .testTag("starmap-preview-close"),
                contentAlignment = Alignment.Center
            ) {
                Text("×", color = StarMuted.copy(alpha = .64f), style = MaterialTheme.typography.titleMedium)
            }
        }
        Text(
            memory.text,
            Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp))
                .clickable(role = Role.Button, onClick = onOpenDetail)
                .padding(vertical = 2.dp),
            color = StarInk,
            style = MaterialTheme.typography.bodyMedium.copy(
                fontSize = 14.sp,
                lineHeight = 22.sp,
                shadow = StarTextShadow
            ),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                if (neighborCount > 0) "✦ 已唤醒本页 $neighborCount 颗近邻星芒" else "✦ 独立星芒",
                Modifier.weight(1f),
                color = StarMuted.copy(alpha = .72f),
                style = MaterialTheme.typography.labelSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                "查看回忆详情 ›",
                Modifier.clip(RoundedCornerShape(50))
                    .clickable(role = Role.Button, onClick = onOpenDetail)
                    .testTag("starmap-open-detail")
                    .padding(horizontal = 4.dp, vertical = 4.dp),
                color = StarChampagne,
                style = MaterialTheme.typography.labelMedium.copy(shadow = StarGoldGlowShadow),
                fontWeight = FontWeight.Medium,
                maxLines = 1
            )
        }
    }
}

/** Borderless floating starlight pager at the bottom edge of deep space. */
@Composable private fun StarMapBorderlessPager(
    pageIndex: Int,
    pageCount: Int,
    onPrev: () -> Unit,
    onNext: () -> Unit,
    onDirectory: () -> Unit
) {
    Row(
        Modifier.fillMaxWidth().padding(top = 2.dp).testTag("starmap-pager"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        val prevEnabled = pageIndex > 0
        val nextEnabled = pageIndex < pageCount - 1
        Text(
            "‹ 上一页",
            Modifier.clip(RoundedCornerShape(50))
                .clickable(enabled = prevEnabled, role = Role.Button, onClick = onPrev)
                .testTag("starmap-prev")
                .padding(horizontal = 6.dp, vertical = 6.dp),
            color = if (prevEnabled) StarChampagne.copy(alpha = .88f) else StarMuted.copy(alpha = .28f),
            style = MaterialTheme.typography.labelMedium
        )
        Column(
            Modifier.weight(1f).clip(RoundedCornerShape(50))
                .clickable(role = Role.Button, onClick = onDirectory)
                .testTag("starmap-page-indicator")
                .padding(vertical = 3.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Text(
                "第 ${pageIndex + 1} / $pageCount 页",
                color = StarInk.copy(alpha = .78f),
                style = MaterialTheme.typography.labelSmall.copy(letterSpacing = 0.8.sp)
            )
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                val shown = min(pageCount, 9)
                repeat(shown) { i ->
                    val active = if (pageCount <= 9) i == pageIndex else {
                        val start = ((pageIndex - 4).coerceIn(0, maxOf(0, pageCount - shown)))
                        i == pageIndex - start
                    }
                    Box(
                        Modifier.width(if (active) 14.dp else 4.dp)
                            .height(if (active) 3.dp else 4.dp)
                            .clip(RoundedCornerShape(50))
                            .background(if (active) StarChampagne else StarMuted.copy(alpha = .30f))
                    )
                }
            }
        }
        Text(
            "下一页 ›",
            Modifier.clip(RoundedCornerShape(50))
                .clickable(enabled = nextEnabled, role = Role.Button, onClick = onNext)
                .testTag("starmap-next")
                .padding(horizontal = 6.dp, vertical = 6.dp),
            color = if (nextEnabled) StarChampagne.copy(alpha = .88f) else StarMuted.copy(alpha = .28f),
            style = MaterialTheme.typography.labelMedium
        )
    }
}

/**
 * 100% borderless floating spiral-galaxy directory overlay.
 * <= 4 realms: spacious alternating floating 3D spiral galaxies linked by interstellar trajectory.
 * > 4 realms: compact borderless mini-spiral rows + borderless offline starlight quick search.
 */
@Composable private fun StarMapDirectoryOverlay(
    book: StarMapBook,
    memoryById: Map<String, StoredMemory>,
    currentPage: Int,
    ambientPhase: Float,
    motion: Boolean,
    onClose: () -> Unit,
    onChoose: (Int) -> Unit
) {
    val compactMode = book.pages.size > 4
    var searchQuery by remember(book.role) { mutableStateOf("") }
    val trimmedQuery = searchQuery.trim()
    val totalStars = remember(book) { book.pages.sumOf { it.stars.size } }
    val visiblePages = remember(book, memoryById, trimmedQuery) {
        if (!compactMode || trimmedQuery.isEmpty()) {
            book.pages.mapIndexed { idx, p -> idx to p }
        } else {
            book.pages.mapIndexedNotNull { idx, p ->
                val titleHit = p.title.contains(trimmedQuery, ignoreCase = true)
                val memHit = p.stars.any { st ->
                    val m = memoryById[st.memoryId]
                    m != null && (m.text.contains(trimmedQuery, ignoreCase = true) ||
                        m.tags.any { tag -> tag.contains(trimmedQuery, ignoreCase = true) })
                }
                if (titleHit || memHit) idx to p else null
            }
        }
    }

    Box(Modifier.fillMaxSize().background(SpaceObsidianTop).testTag("starmap-directory-overlay")) {
        StarMapDeepSpaceBackdrop(bandAngleDeg = 28f, phase = ambientPhase, motion = motion, seed = 73, modifier = Modifier.matchParentSize())
        Column(Modifier.fillMaxSize()) {
            Row(
                Modifier.fillMaxWidth()
                    .background(Brush.verticalGradient(listOf(Color(0xD9030610), Color.Transparent)))
                    .padding(horizontal = 18.dp, vertical = 14.dp),
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(
                        "星域目录",
                        color = StarInk,
                        style = MaterialTheme.typography.titleLarge.copy(letterSpacing = 1.sp, shadow = StarTextShadow),
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        "共 ${book.pages.size} 处星系 · $totalStars 颗回忆星",
                        color = StarMuted.copy(alpha = .62f),
                        style = MaterialTheme.typography.labelSmall
                    )
                }
                Text(
                    "关闭 ×",
                    Modifier.clip(RoundedCornerShape(50))
                        .clickable(role = Role.Button, onClick = onClose)
                        .testTag("starmap-directory-close")
                        .padding(horizontal = 6.dp, vertical = 6.dp),
                    color = StarInk.copy(alpha = .82f),
                    style = MaterialTheme.typography.labelLarge
                )
            }

            if (compactMode) {
                Column(Modifier.fillMaxWidth().padding(horizontal = 18.dp).padding(bottom = 8.dp)) {
                    Row(
                        Modifier.fillMaxWidth().padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text("✦", color = StarChampagne.copy(alpha = .82f), style = MaterialTheme.typography.labelMedium)
                        Box(Modifier.weight(1f)) {
                            if (searchQuery.isEmpty()) {
                                Text(
                                    "搜索星域名或回忆关键词…",
                                    color = StarMuted.copy(alpha = .46f),
                                    style = MaterialTheme.typography.bodyMedium
                                )
                            }
                            BasicTextField(
                                value = searchQuery,
                                onValueChange = { searchQuery = it.take(40) },
                                singleLine = true,
                                textStyle = MaterialTheme.typography.bodyMedium.copy(color = StarInk),
                                cursorBrush = SolidColor(StarChampagne),
                                modifier = Modifier.fillMaxWidth().testTag("starmap-directory-search")
                            )
                        }
                        if (searchQuery.isNotEmpty()) {
                            Text(
                                "×",
                                Modifier.clip(CircleShape).clickable(role = Role.Button) { searchQuery = "" }.padding(horizontal = 6.dp, vertical = 2.dp),
                                color = StarMuted.copy(alpha = .72f),
                                style = MaterialTheme.typography.titleMedium
                            )
                        }
                    }
                    Canvas(Modifier.fillMaxWidth().height(1.dp)) {
                        drawLine(
                            Brush.horizontalGradient(listOf(StarChampagne.copy(alpha = .36f), SpectralBlue.copy(alpha = .20f), Color.Transparent)),
                            Offset.Zero,
                            Offset(size.width, 0f),
                            strokeWidth = 1.dp.toPx()
                        )
                    }
                    if (trimmedQuery.isNotEmpty()) {
                        Text(
                            if (visiblePages.isNotEmpty()) "✦ 找到 ${visiblePages.size} 座包含「$trimmedQuery」的星系"
                            else "未找到包含「$trimmedQuery」的回忆星系",
                            Modifier.padding(top = 6.dp),
                            color = StarChampagne.copy(alpha = .76f),
                            style = MaterialTheme.typography.labelSmall
                        )
                    }
                }
            }

            if (visiblePages.isEmpty()) {
                Box(Modifier.fillMaxWidth().weight(1f).padding(28.dp), contentAlignment = Alignment.Center) {
                    Text(
                        "这片星海里还没有包含「$trimmedQuery」的回忆\n换个关键词试试，或点右上角清空",
                        color = StarMuted.copy(alpha = .62f),
                        style = MaterialTheme.typography.bodySmall,
                        textAlign = TextAlign.Center
                    )
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize().testTag("starmap-directory-grid"),
                    contentPadding = PaddingValues(top = 4.dp, bottom = 26.dp)
                ) {
                    itemsIndexed(visiblePages, key = { _, pair -> pair.first }) { listIdx, (pageIdx, page) ->
                        val active = pageIdx == currentPage
                        val (coreCol, armCol) = pageNebulaColors(page, memoryById)
                        val whisper = pageHeroWhisper(page, memoryById, trimmedQuery)
                        val spin = pageIdx * 1.3f + if (motion) ambientPhase * 2f * PI.toFloat() * .35f else 0f
                        if (compactMode) {
                            Column(
                                Modifier.fillMaxWidth()
                                    .clickable(role = Role.Button) { onChoose(pageIdx) }
                                    .testTag("starmap-directory-page-$pageIdx")
                            ) {
                                Row(
                                    Modifier.fillMaxWidth().padding(start = 8.dp, end = 18.dp, top = 8.dp, bottom = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    Canvas(Modifier.width(92.dp).height(72.dp)) {
                                        drawSpiralGalaxy(
                                            center = Offset(size.width * .52f, size.height * .50f),
                                            scaleR = size.minDimension * .42f,
                                            coreColor = coreCol,
                                            armColor = armCol,
                                            tiltDeg = if (pageIdx % 2 == 0) -20f else 18f,
                                            squashY = .45f,
                                            spinRad = spin,
                                            seed = pageIdx * 23 + 9,
                                            active = active,
                                            stepCount = 16
                                        )
                                    }
                                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                                            Text(
                                                "第 ${(pageIdx + 1).toString().padStart(2, '0')} 星域",
                                                color = StarMuted.copy(alpha = .54f),
                                                style = MaterialTheme.typography.labelSmall.copy(letterSpacing = 1.sp)
                                            )
                                            if (active) {
                                                Text(
                                                    "✦ 当前",
                                                    color = StarChampagne,
                                                    style = MaterialTheme.typography.labelSmall.copy(shadow = StarGoldGlowShadow)
                                                )
                                            }
                                        }
                                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                            Text(
                                                page.title,
                                                Modifier.weight(1f),
                                                color = StarInk,
                                                style = MaterialTheme.typography.titleSmall.copy(shadow = StarTextShadow),
                                                fontWeight = FontWeight.SemiBold,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                            Text(
                                                "${page.stars.size} 颗星 ›",
                                                color = StarMuted.copy(alpha = .66f),
                                                style = MaterialTheme.typography.labelSmall,
                                                maxLines = 1
                                            )
                                        }
                                        if (whisper.isNotEmpty()) {
                                            Text(
                                                whisper,
                                                color = StarMuted.copy(alpha = .62f),
                                                style = MaterialTheme.typography.labelSmall,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                    }
                                }
                                if (listIdx < visiblePages.lastIndex) {
                                    Canvas(Modifier.fillMaxWidth().padding(start = 110.dp, end = 18.dp).height(1.dp)) {
                                        drawLine(
                                            Brush.horizontalGradient(listOf(StarChampagne.copy(alpha = .11f), Color.Transparent)),
                                            Offset.Zero,
                                            Offset(size.width, 0f),
                                            strokeWidth = .7.dp.toPx()
                                        )
                                    }
                                }
                            }
                        } else {
                            // Spacious borderless floating spiral galaxy directly suspended in deep space
                            val alignLeft = pageIdx % 2 == 0
                            Box(
                                Modifier.fillMaxWidth().height(218.dp)
                                    .clickable(role = Role.Button) { onChoose(pageIdx) }
                                    .testTag("starmap-directory-page-$pageIdx")
                            ) {
                                Canvas(Modifier.matchParentSize()) {
                                    val w = size.width
                                    val h = size.height
                                    val gx = w * (if (alignLeft) .58f else .42f)
                                    val gy = h * .40f
                                    val scaleR = min(w * .27f, h * .42f)
                                    // Whisper-faint dotted cosmic meridian leading to the next floating galaxy below
                                    if (listIdx < visiblePages.lastIndex) {
                                        val nextGx = w * (if (!alignLeft) .58f else .42f)
                                        val traj = Path().apply {
                                            moveTo(gx, gy + scaleR * .30f)
                                            quadraticTo((gx + nextGx) * .5f + (if (alignLeft) 22.dp.toPx() else -22.dp.toPx()), h * .76f, nextGx, h)
                                        }
                                        drawPath(
                                            traj,
                                            Brush.verticalGradient(listOf(Color.Transparent, SpectralBlue.copy(alpha = .15f), Color.Transparent), startY = gy, endY = h),
                                            style = Stroke(.7.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(3.dp.toPx(), 6.dp.toPx()), 0f))
                                        )
                                    }
                                    drawSpiralGalaxy(
                                        center = Offset(gx, gy),
                                        scaleR = scaleR,
                                        coreColor = coreCol,
                                        armColor = armCol,
                                        tiltDeg = if (alignLeft) -20f else 17f,
                                        squashY = .45f,
                                        spinRad = spin,
                                        seed = pageIdx * 29 + 11,
                                        active = active,
                                        stepCount = 24
                                    )
                                    // Real miniature optical memory constellation gleaming inside this floating galaxy
                                    val starPts = page.stars.take(10).associate { s ->
                                        s.memoryId to Offset(
                                            gx + (s.x - .5f) * scaleR * 1.55f,
                                            gy + (s.y - .5f) * scaleR * .82f
                                        )
                                    }
                                    for (s in page.stars.take(10)) {
                                        val nb = s.neighborIds.firstOrNull() ?: continue
                                        if (s.memoryId >= nb) continue
                                        val a = starPts[s.memoryId] ?: continue
                                        val b = starPts[nb] ?: continue
                                        drawLine(
                                            (if (active) StarChampagne else SpectralBlue).copy(alpha = if (active) .24f else .15f),
                                            a,
                                            b,
                                            .65.dp.toPx()
                                        )
                                    }
                                    for (s in page.stars.take(10)) {
                                        val pos = starPts[s.memoryId] ?: continue
                                        val m = memoryById[s.memoryId]
                                        val col = m?.let { starCategoryColor(it.category) } ?: SpectralSilver
                                        val isCore = m?.core == true
                                        drawOpticalStar(
                                            pos,
                                            (if (isCore) 2.8f else 1.8f).dp.toPx(),
                                            col,
                                            hero = isCore,
                                            brightness = if (active) .98f else .80f
                                        )
                                    }
                                }
                                Column(
                                    Modifier.align(if (alignLeft) Alignment.BottomStart else Alignment.BottomEnd)
                                        .fillMaxWidth()
                                        .padding(horizontal = 22.dp, vertical = 12.dp),
                                    horizontalAlignment = if (alignLeft) Alignment.Start else Alignment.End,
                                    verticalArrangement = Arrangement.spacedBy(3.dp)
                                ) {
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                                        Text(
                                            "第 ${(pageIdx + 1).toString().padStart(2, '0')} 星域",
                                            color = StarMuted.copy(alpha = .58f),
                                            style = MaterialTheme.typography.labelSmall.copy(letterSpacing = 1.2.sp)
                                        )
                                        if (active) {
                                            Text(
                                                "✦ 当前所在",
                                                color = StarChampagne,
                                                style = MaterialTheme.typography.labelSmall.copy(shadow = StarGoldGlowShadow)
                                            )
                                        }
                                    }
                                    Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Text(
                                            page.title,
                                            color = StarInk,
                                            style = MaterialTheme.typography.titleMedium.copy(letterSpacing = 0.6.sp, shadow = StarTextShadow),
                                            fontWeight = FontWeight.SemiBold,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Text(
                                            "${page.stars.size} 颗星 ›",
                                            color = StarMuted.copy(alpha = .68f),
                                            style = MaterialTheme.typography.labelSmall,
                                            maxLines = 1
                                        )
                                    }
                                    if (whisper.isNotEmpty()) {
                                        Text(
                                            whisper,
                                            Modifier.widthIn(max = 290.dp),
                                            color = StarMuted.copy(alpha = .68f),
                                            style = MaterialTheme.typography.labelSmall.copy(shadow = StarTextShadow),
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                            }
                        }
                    }
                    if (!compactMode) {
                        item(key = "directory-cosmos-note") {
                            Text(
                                "回忆继续增多时，每满 28 颗星会自动凝结成下一座星系",
                                Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 14.dp),
                                color = StarMuted.copy(alpha = .44f),
                                style = MaterialTheme.typography.labelSmall,
                                textAlign = TextAlign.Center
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable private fun ColumnScope.StarMapStatusCard(
    title: String,
    subtitle: String,
    tag: String,
    ambientPhase: Float,
    motion: Boolean,
    loadingMode: Boolean = false,
    actionLabel: String? = null,
    actionTag: String? = null,
    onAction: (() -> Unit)? = null
) {
    val loadingPhrases = listOf("正在点亮星穹…", "正在连起相近回忆…", "正在展开记忆星系…")
    val activeStep = if (loadingMode && motion) ((ambientPhase * 9f).toInt() % loadingPhrases.size) else 0
    val shownTitle = if (loadingMode && motion) loadingPhrases[activeStep] else title
    val titleAlpha = if (loadingMode && motion) {
        (.72f + .28f * (.5f + .5f * sin(2 * PI * ambientPhase * 6f).toFloat())).coerceIn(.68f, 1f)
    } else 1f
    Box(Modifier.fillMaxWidth().weight(1f).padding(horizontal = 26.dp), contentAlignment = Alignment.Center) {
        Column(
            Modifier.fillMaxWidth().testTag(tag).padding(vertical = 20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Canvas(Modifier.size(if (loadingMode) 142.dp else 78.dp)) {
                val c = Offset(size.width * .5f, size.height * .5f)
                val r = size.minDimension * .46f
                val spin = if (motion) ambientPhase * 2f * PI.toFloat() * (if (loadingMode) 1.5f else .65f) else .5f
                if (loadingMode) {
                    val outerDeg = if (motion) ambientPhase * 360f * 1.4f else 24f
                    val innerDeg = if (motion) -ambientPhase * 360f * 2.1f else -18f
                    drawCircle(StarChampagne.copy(alpha = .15f), r * .94f, c, style = Stroke(.8.dp.toPx()))
                    rotate(outerDeg, c) {
                        val arcR = r * .84f
                        val tl = Offset(c.x - arcR, c.y - arcR)
                        val sz = Size(arcR * 2f, arcR * 2f)
                        drawArc(StarChampagne.copy(alpha = .48f), 20f, 76f, false, tl, sz, style = Stroke(1.1.dp.toPx(), cap = StrokeCap.Round))
                        drawArc(StarPortalCyan.copy(alpha = .38f), 200f, 76f, false, tl, sz, style = Stroke(1.1.dp.toPx(), cap = StrokeCap.Round))
                    }
                    rotate(innerDeg, c) {
                        drawCircle(
                            SpectralBlue.copy(alpha = .20f),
                            r * .68f,
                            c,
                            style = Stroke(.7.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(3.dp.toPx(), 6.dp.toPx()), 0f))
                        )
                    }
                    // Six converging starlight motes drifting inward toward the central galaxy core
                    for (i in 0 until 6) {
                        val cycle = if (motion) ((ambientPhase * 4.5f + i / 6f) % 1f) else (.25f + i * .11f)
                        val eased = 1f - (1f - cycle).pow(2)
                        val baseAngle = (i * 60f + if (motion) ambientPhase * 120f else 18f) * (PI / 180.0).toFloat()
                        val dist = r * (.96f - eased * .72f)
                        val tailDist = r * (.96f - (eased - .18f).coerceAtLeast(0f) * .72f)
                        val pt = Offset(c.x + cos(baseAngle) * dist, c.y + sin(baseAngle) * dist)
                        val tail = Offset(c.x + cos(baseAngle - .18f) * tailDist, c.y + sin(baseAngle - .18f) * tailDist)
                        val alpha = sin(cycle * PI).toFloat().coerceIn(.15f, .92f)
                        val col = if (i % 2 == 0) StarChampagne else StarPortalCyan
                        drawLine(
                            Brush.linearGradient(listOf(Color.Transparent, col.copy(alpha = alpha * .65f)), start = tail, end = pt),
                            tail,
                            pt,
                            strokeWidth = 1.dp.toPx(),
                            cap = StrokeCap.Round
                        )
                        drawCircle(Color.White.copy(alpha = alpha), 1.7.dp.toPx(), pt)
                    }
                }
                drawSpiralGalaxy(
                    center = c,
                    scaleR = size.minDimension * (if (loadingMode) .30f else .34f),
                    coreColor = SpectralGold,
                    armColor = SpectralBlue,
                    tiltDeg = -18f,
                    squashY = .48f,
                    spinRad = spin,
                    seed = 19,
                    active = true,
                    stepCount = 16
                )
                val corePulse = if (motion) .92f + .16f * sin(2 * PI * ambientPhase * 5f).toFloat() else 1.05f
                drawOpticalStar(c, (if (loadingMode) 4.8f else 4.2f).dp.toPx(), SpectralGold, hero = true, brightness = corePulse)
            }
            Text(
                shownTitle,
                color = StarInk.copy(alpha = titleAlpha),
                style = MaterialTheme.typography.titleMedium.copy(
                    letterSpacing = if (loadingMode) 1.sp else 0.sp,
                    shadow = if (loadingMode) StarGoldGlowShadow else StarTextShadow
                ),
                textAlign = TextAlign.Center
            )
            if (loadingMode) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    repeat(loadingPhrases.size) { idx ->
                        val active = idx == activeStep
                        Box(
                            Modifier.width(if (active) 16.dp else 5.dp)
                                .height(3.dp)
                                .clip(RoundedCornerShape(50))
                                .background(if (active) StarChampagne.copy(alpha = .90f) else StarMuted.copy(alpha = .28f))
                        )
                    }
                }
            } else if (subtitle.isNotBlank()) {
                Text(
                    subtitle,
                    color = StarMuted.copy(alpha = .74f),
                    style = MaterialTheme.typography.bodySmall,
                    textAlign = TextAlign.Center
                )
            }
            if (actionLabel != null && onAction != null) {
                Text(
                    actionLabel,
                    Modifier.padding(top = 6.dp).clip(RoundedCornerShape(50))
                        .clickable(role = Role.Button, onClick = onAction)
                        .then(if (actionTag != null) Modifier.testTag(actionTag) else Modifier)
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    color = StarChampagne,
                    style = MaterialTheme.typography.labelLarge.copy(shadow = StarGoldGlowShadow),
                    fontWeight = FontWeight.Medium
                )
            }
        }
    }
}

@Composable
private fun StarMapCompanionSlot(
    memoryId: String,
    similarHits: List<SimilarMemoryHit>?,
    ambientPhase: Float,
    motion: Boolean,
    onOpenCompanion: (StoredMemory) -> Unit,
) {
    var activeCompanion by remember(memoryId) { mutableIntStateOf(0) }
    val hits = similarHits.orEmpty()
    val safeCompanion = if (hits.isEmpty()) 0 else activeCompanion.coerceIn(0, hits.lastIndex)
    LaunchedEffect(hits.size) {
        if (hits.isNotEmpty() && activeCompanion !in hits.indices) activeCompanion = 0
    }
    when {
        similarHits == null -> Text(
            "正在感应附近共鸣星芒…",
            Modifier.padding(vertical = 18.dp),
            color = StarMuted.copy(alpha = .52f),
            style = MaterialTheme.typography.labelSmall,
        )
        hits.isNotEmpty() -> SoftReveal(!motion) {
            StarMapCompanionOrbit(
                memoryId = memoryId,
                hits = hits,
                selectedIndex = safeCompanion,
                ambientPhase = ambientPhase,
                motion = motion,
                onSelect = { activeCompanion = it },
                onOpen = onOpenCompanion,
            )
        }
    }
}

/**
 * Seamless deep-space detail view opened from Memory Star Map.
 * Keeps the user inside the same obsidian starry sky: zoomed-in hero star,
 * luminous clarity filament, tappable/swipeable companion star orbit arc, and borderless actions.
 */
@Composable internal fun StarMapCosmicDetailScreen(
    memory: StoredMemory,
    clarityValue: Double,
    dialogue: SourceDialogue?,
    canJumpChat: Boolean,
    similarHits: List<SimilarMemoryHit>?,
    editable: Boolean,
    busy: Boolean,
    onBack: () -> Unit,
    onToggleCore: () -> Unit,
    onToggleLock: () -> Unit,
    onOpenSnapshot: () -> Unit,
    onJumpChat: (SourceRef) -> Unit,
    onOpenCompanion: (StoredMemory) -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit
) {
    val motion = rememberStarMapMotion()
    val ambientPhase = rememberStarMapPhase(motion)
    val starColor = starCategoryColor(memory.category)
    val displayAt = memory.memoryDisplayTime()

    Box(Modifier.fillMaxSize().background(SpaceObsidianTop).testTag("starmap-cosmic-detail")) {
        StarMapDeepSpaceBackdrop(
            bandAngleDeg = -22f,
            phase = ambientPhase,
            motion = motion,
            seed = (starHashValue(memory.id) and 0xFF) + 31,
            modifier = Modifier.matchParentSize()
        )
        Column(Modifier.fillMaxSize()) {
            // Minimal borderless top bar
            Row(
                Modifier.fillMaxWidth()
                    .background(Brush.verticalGradient(listOf(Color(0xCC030610), Color.Transparent)))
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Box(
                    Modifier.size(40.dp).clip(CircleShape)
                        .clickable(role = Role.Button, onClick = onBack)
                        .testTag("back")
                        .semantics { contentDescription = "返回" },
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        "‹",
                        color = StarInk.copy(alpha = .90f),
                        fontSize = 28.sp,
                        lineHeight = 28.sp,
                        style = MaterialTheme.typography.titleLarge.copy(shadow = StarTextShadow),
                        modifier = Modifier.offset(y = (-1).dp)
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (memory.category.modern) {
                        Box(
                            Modifier.clip(RoundedCornerShape(10.dp))
                                .clickable(enabled = editable && !busy, role = Role.Button, onClick = onEdit)
                                .testTag("memory-edit")
                                .padding(horizontal = 10.dp, vertical = 7.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                "修改",
                                color = if (editable && !busy) StarChampagne else StarMuted.copy(alpha = .35f),
                                style = MaterialTheme.typography.labelLarge.copy(shadow = StarGoldGlowShadow),
                                fontWeight = FontWeight.Medium
                            )
                        }
                    }
                    Box(
                        Modifier.clip(RoundedCornerShape(10.dp))
                            .clickable(enabled = editable && !busy, role = Role.Button, onClick = onDelete)
                            .testTag("memory-delete")
                            .padding(horizontal = 10.dp, vertical = 7.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            "删除",
                            color = if (editable && !busy) Color(0xFFF0A29A) else StarMuted.copy(alpha = .35f),
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.Medium
                        )
                    }
                }
            }

            Column(
                Modifier.weight(1f).fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 22.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                // Zoomed-in hero optical star
                Canvas(Modifier.fillMaxWidth().height(98.dp)) {
                    val c = Offset(size.width * .5f, size.height * .5f)
                    val breath = if (motion) .94f + .06f * sin(2 * PI * ambientPhase * 2.8f).toFloat() else 1f
                    val spin = if (motion) ambientPhase * 360f * .22f else 18f
                    drawCircle(StarChampagne.copy(alpha = .14f), 38.dp.toPx(), c, style = Stroke(.8.dp.toPx()))
                    rotate(-spin, c) {
                        drawCircle(
                            StarPortalCyan.copy(alpha = .15f),
                            25.dp.toPx(),
                            c,
                            style = Stroke(.7.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(3.dp.toPx(), 6.dp.toPx()), 0f))
                        )
                    }
                    drawOpticalStar(c, (if (memory.core) 9.8f else 8.4f).dp.toPx() * breath, starColor, hero = true, brightness = 1.12f)
                }

                // Category + date whisper
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    if (memory.core) {
                        Text("✧", color = StarChampagne, style = MaterialTheme.typography.labelSmall)
                    }
                    Text(
                        "${memory.category.label} · ${memoryUiDate(displayAt)}",
                        color = StarMuted.copy(alpha = .72f),
                        style = MaterialTheme.typography.labelSmall.copy(letterSpacing = 0.6.sp),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                Spacer(Modifier.height(12.dp))

                // Centered full memory text
                Text(
                    memory.text,
                    Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                    color = StarInk,
                    style = MaterialTheme.typography.bodyLarge.copy(
                        fontSize = 17.sp,
                        lineHeight = 29.sp,
                        shadow = StarTextShadow
                    ),
                    textAlign = TextAlign.Center
                )

                val extraNotes = buildList {
                    memory.annualMonthDay?.let { add("生日 $it") }
                    memory.dueDate?.let { add("到期提醒 $it") }
                }
                if (extraNotes.isNotEmpty()) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        extraNotes.joinToString(" · "),
                        color = StarChampagne.copy(alpha = .78f),
                        style = MaterialTheme.typography.labelSmall,
                        textAlign = TextAlign.Center
                    )
                }

                Spacer(Modifier.height(22.dp))

                // Luminous hairline clarity filament progress bar
                val fraction = (clarityValue / 100.0).toFloat().coerceIn(0.06f, 1f)
                Column(Modifier.fillMaxWidth().padding(horizontal = 6.dp).testTag("starmap-clarity-bar")) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            "星辉清晰度",
                            color = StarMuted.copy(alpha = .58f),
                            style = MaterialTheme.typography.labelSmall.copy(letterSpacing = 0.5.sp)
                        )
                        Text(
                            memoryCosmicClarityLabel(clarityValue),
                            color = StarChampagne.copy(alpha = .88f),
                            style = MaterialTheme.typography.labelSmall
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    Canvas(Modifier.fillMaxWidth().height(12.dp)) {
                        val cy = size.height * .5f
                        val pad = 3.dp.toPx()
                        val trackW = (size.width - pad * 2f).coerceAtLeast(1f)
                        val tipX = pad + trackW * fraction
                        drawLine(
                            StarMuted.copy(alpha = .16f),
                            Offset(pad, cy),
                            Offset(size.width - pad, cy),
                            strokeWidth = 1.8.dp.toPx(),
                            cap = StrokeCap.Round
                        )
                        drawLine(
                            Brush.horizontalGradient(
                                listOf(StarPortalCyan.copy(alpha = .36f), StarChampagne.copy(alpha = .90f), Color.White),
                                startX = pad,
                                endX = tipX
                            ),
                            Offset(pad, cy),
                            Offset(tipX, cy),
                            strokeWidth = 2.dp.toPx(),
                            cap = StrokeCap.Round
                        )
                        drawCircle(
                            Brush.radialGradient(
                                listOf(Color.White, StarChampagne.copy(alpha = .58f), Color.Transparent),
                                center = Offset(tipX, cy),
                                radius = 7.dp.toPx()
                            ),
                            radius = 7.dp.toPx(),
                            center = Offset(tipX, cy)
                        )
                        drawCircle(Color.White, 2.3.dp.toPx(), Offset(tipX, cy))
                    }
                }

                // Optional source chat whisper directly in deep space
                val firstEvidence = memory.evidence.firstOrNull()
                if (firstEvidence != null) {
                    Spacer(Modifier.height(18.dp))
                    Column(
                        Modifier.fillMaxWidth().padding(horizontal = 6.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        val quoteText = dialogue?.user?.text ?: firstEvidence.quote.ifBlank { firstEvidence.snapshot }
                        if (quoteText.isNotBlank()) {
                            Text(
                                "“${quoteText.replace('\n', ' ').trim()}”",
                                color = StarMuted.copy(alpha = .68f),
                                style = MaterialTheme.typography.bodySmall.copy(lineHeight = 20.sp),
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                textAlign = TextAlign.Center
                            )
                        }
                        if (canJumpChat) {
                            Text(
                                "跳到这段聊天 ›",
                                Modifier.clip(RoundedCornerShape(50))
                                    .clickable(role = Role.Button) { onJumpChat(firstEvidence.source) }
                                    .testTag("memory-jump-chat")
                                    .padding(horizontal = 10.dp, vertical = 4.dp),
                                color = StarPortalCyan.copy(alpha = .86f),
                                style = MaterialTheme.typography.labelSmall
                            )
                        }
                    }
                }

                Spacer(Modifier.height(22.dp))

                // Interactive curved satellite orbit arc (tap OR swipe / slide across stars!)
                StarMapCompanionSlot(
                    memoryId = memory.id,
                    similarHits = similarHits,
                    ambientPhase = ambientPhase,
                    motion = motion,
                    onOpenCompanion = onOpenCompanion
                )

                Spacer(Modifier.height(18.dp))
            }

            // Unified cosmic floating island (Core pearl prism + mechanical Lock + Source)
            Box(
                Modifier.fillMaxWidth()
                    .background(
                        Brush.verticalGradient(
                            0f to Color.Transparent,
                            0.35f to Color(0xCC030610),
                            1f to Color(0xFA030610)
                        )
                    )
                    .navigationBarsPadding()
                    .padding(bottom = 6.dp)
            ) {
                MemoryDetailFloatingDock(
                    core = memory.core,
                    locked = memory.locked,
                    showSource = memory.evidence.isNotEmpty() || !memory.category.modern,
                    enabled = editable && !busy,
                    lockEnabled = editable,
                    theme = MemoryDockTheme.COSMIC,
                    coreTag = "starmap-detail-core-chip",
                    onToggleCore = onToggleCore,
                    onToggleLock = onToggleLock,
                    onOpenSource = onOpenSnapshot,
                )
            }
        }
    }
}

/**
 * Interactive curved satellite orbit arc:
 * - Tap any satellite star on the arc to illuminate its memory whisper.
 * - Press and slide horizontally across the arc to smoothly scrub from star to star.
 * - Swipe left/right across the quote area below to step to adjacent companion stars.
 */
@Composable internal fun StarMapCompanionOrbit(
    memoryId: String,
    hits: List<SimilarMemoryHit>,
    selectedIndex: Int,
    ambientPhase: Float,
    motion: Boolean,
    onSelect: (Int) -> Unit,
    onOpen: (StoredMemory) -> Unit
) {
    if (hits.isEmpty()) return
    key(memoryId, hits.size) {
        val density = LocalDensity.current
        var orbitSize by remember { mutableStateOf(IntSize.Zero) }
        val latestHits by rememberUpdatedState(hits)
        val latestSelected by rememberUpdatedState(selectedIndex)
        val latestOnSelect by rememberUpdatedState(onSelect)
        val markerHalf = with(density) { 16.dp.toPx() }
        val pagerState = rememberPagerState(initialPage = selectedIndex.coerceIn(0, hits.lastIndex)) { hits.size }

        LaunchedEffect(pagerState) {
            snapshotFlow { pagerState.settledPage }
                .distinctUntilChanged()
                .collect { settled ->
                    if (settled in latestHits.indices && settled != latestSelected) {
                        latestOnSelect(settled)
                    }
                }
        }

        LaunchedEffect(selectedIndex, motion) {
            val target = selectedIndex.coerceIn(0, hits.lastIndex)
            if (target == pagerState.currentPage && pagerState.currentPageOffsetFraction == 0f) return@LaunchedEffect
            if (motion) {
                pagerState.animateScrollToPage(
                    page = target,
                    animationSpec = tween(320, easing = CubicBezierEasing(0.22f, 1f, 0.36f, 1f)),
                )
            } else {
                pagerState.scrollToPage(target)
            }
        }

        fun starOffsets(width: Float, height: Float, count: Int): List<Offset> {
            if (width <= 1f || height <= 1f || count <= 0) return emptyList()
            val start = Offset(width * .09f, height * .68f)
            val control = Offset(width * .50f, height * .10f)
            val end = Offset(width * .91f, height * .68f)
            return List(count) { idx ->
                val t = if (count == 1) .5f else (.08f + idx.toFloat() / (count - 1) * .84f)
                quadPoint(start, control, end, t)
            }
        }

        val points = remember(orbitSize, hits.size) {
            starOffsets(orbitSize.width.toFloat(), orbitSize.height.toFloat(), hits.size)
        }
        val latestPoints by rememberUpdatedState(points)

        Column(
            Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                if (hits.size > 1) "附近 ${hits.size} 颗共鸣伴星 · 轻点或滑动切换" else "附近 1 颗共鸣伴星",
                color = StarMuted.copy(alpha = .58f),
                style = MaterialTheme.typography.labelSmall.copy(letterSpacing = 0.6.sp)
            )
            Spacer(Modifier.height(4.dp))
            Box(
                Modifier.fillMaxWidth().height(64.dp)
                    .testTag("starmap-companion-orbit")
                    .onSizeChanged { orbitSize = it }
                    .pointerInput(memoryId, hits.size) {
                        fun nearestIndex(pos: Offset): Int? {
                            val pts = latestPoints
                            if (pts.isEmpty()) return null
                            return pts.indices.minByOrNull { i -> abs(pts[i].x - pos.x) }
                        }
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false)
                            if (down.isConsumed || latestPoints.isEmpty()) return@awaitEachGesture
                            var lastPos = down.position
                            var totalDx = 0f
                            var totalDy = 0f
                            var scrubbing = false
                            var lifted = false
                            while (true) {
                                val event = awaitPointerEvent()
                                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                if (!change.pressed) {
                                    lastPos = change.position
                                    lifted = true
                                    break
                                }
                                val dx = change.position.x - lastPos.x
                                val dy = change.position.y - lastPos.y
                                lastPos = change.position
                                totalDx += dx
                                totalDy += dy
                                if (!scrubbing && abs(totalDx) > viewConfiguration.touchSlop * .6f && abs(totalDx) >= abs(totalDy)) {
                                    scrubbing = true
                                }
                                if (scrubbing) {
                                    change.consume()
                                    nearestIndex(change.position)?.let { idx ->
                                        if (idx != latestSelected) latestOnSelect(idx)
                                    }
                                }
                            }
                            if (!scrubbing && lifted) {
                                nearestIndex(lastPos)?.let { idx ->
                                    if (idx != latestSelected) latestOnSelect(idx)
                                }
                            }
                        }
                    }
            ) {
                Canvas(Modifier.fillMaxSize()) {
                    val w = size.width
                    val h = size.height
                    val start = Offset(w * .09f, h * .68f)
                    val control = Offset(w * .50f, h * .10f)
                    val end = Offset(w * .91f, h * .68f)
                    val arcPath = Path().apply {
                        moveTo(start.x, start.y)
                        quadraticTo(control.x, control.y, end.x, end.y)
                    }
                    drawPath(
                        arcPath,
                        StarPortalCyan.copy(alpha = .22f),
                        style = Stroke(
                            width = .95.dp.toPx(),
                            cap = StrokeCap.Round,
                            pathEffect = PathEffect.dashPathEffect(floatArrayOf(3.dp.toPx(), 4.5.dp.toPx()), 0f)
                        )
                    )
                    val pts = starOffsets(w, h, hits.size)
                    val liveOrbitPos = (pagerState.currentPage + pagerState.currentPageOffsetFraction)
                        .coerceIn(0f, hits.lastIndex.toFloat())
                    val liveT = if (hits.size == 1) 0.5f else (0.08f + (liveOrbitPos / (hits.size - 1)) * 0.84f)
                    val livePt = quadPoint(start, control, end, liveT)
                    drawLine(
                        Brush.verticalGradient(
                            listOf(StarChampagne.copy(alpha = .58f), StarChampagne.copy(alpha = .08f)),
                            startY = livePt.y + 8.dp.toPx(),
                            endY = h
                        ),
                        Offset(livePt.x, livePt.y + 8.dp.toPx()),
                        Offset(livePt.x, h),
                        strokeWidth = .9.dp.toPx(),
                        cap = StrokeCap.Round
                    )
                    drawCircle(StarChampagne.copy(alpha = .46f), 11.dp.toPx(), livePt, style = Stroke(.85.dp.toPx()))
                    pts.forEachIndexed { idx, pt ->
                        val hit = hits[idx]
                        val col = starCategoryColor(hit.memory.category)
                        val focus = (1f - abs(liveOrbitPos - idx)).coerceIn(0f, 1f)
                        val pulse = if (motion) .94f + .06f * sin(2 * PI * (ambientPhase * 2.4f + idx * .31f)).toFloat() else 1f
                        val starDp = 3.1f + 2.1f * focus
                        val brightness = 0.78f + 0.38f * focus
                        drawOpticalStar(pt, starDp.dp.toPx() * pulse, col, hero = focus > 0.55f, brightness = brightness)
                    }
                }
                // Accessibility & test semantic nodes for each satellite star
                if (orbitSize != IntSize.Zero) {
                    points.forEachIndexed { idx, pt ->
                        val hit = hits[idx]
                        Box(
                            Modifier.offset {
                                IntOffset((pt.x - markerHalf).roundToInt(), (pt.y - markerHalf).roundToInt())
                            }.size(32.dp)
                                .testTag("starmap-companion-${hit.memory.id}")
                                .semantics {
                                    contentDescription = "共鸣伴星 ${idx + 1}"
                                    role = Role.Button
                                    onClick(label = "切换到这颗伴星") {
                                        onSelect(idx)
                                        true
                                    }
                                }
                        )
                    }
                }
            }

            HorizontalPager(
                state = pagerState,
                modifier = Modifier.fillMaxWidth()
                    .testTag("starmap-companion-whisper")
                    .padding(top = 6.dp, bottom = 4.dp),
                beyondViewportPageCount = 0,
                userScrollEnabled = hits.size > 1,
            ) { page ->
                val hit = hits[page]
                val isCurrentPage = page == pagerState.currentPage
                val baseModifier = if (motion) {
                    Modifier.fillMaxWidth().graphicsLayer {
                        val absOff = abs((pagerState.currentPage - page) + pagerState.currentPageOffsetFraction).coerceIn(0f, 1f)
                        alpha = (1f - absOff * 0.78f).coerceIn(0.22f, 1f)
                        val scale = 1f - absOff * 0.05f
                        scaleX = scale
                        scaleY = scale
                    }
                } else {
                    Modifier.fillMaxWidth()
                }
                val pageModifier = if (isCurrentPage) baseModifier else baseModifier.clearAndSetSemantics {}
                Box(pageModifier) {
                    StarMapCompanionWhisperBody(hit, onOpen)
                }
            }
        }
    }
}

@Composable private fun StarMapCompanionWhisperBody(
    hit: SimilarMemoryHit,
    onOpen: (StoredMemory) -> Unit
) {
    val percent = (hit.score * 100).let { it.toInt() + if (it - it.toInt() >= 0.5) 1 else 0 }.coerceIn(0, 100)
    val hitDate = hit.memory.memoryDisplayTime()
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(
            "${memoryTimelineDate(hitDate)} · $percent% 共鸣",
            color = StarPortalCyan.copy(alpha = .84f),
            style = MaterialTheme.typography.labelSmall.copy(letterSpacing = 0.4.sp)
        )
        Text(
            "“${hit.memory.text.replace('\n', ' ').trim()}”",
            color = StarInk.copy(alpha = .88f),
            style = MaterialTheme.typography.bodyMedium.copy(
                fontSize = 13.5.sp,
                lineHeight = 22.sp,
                shadow = StarTextShadow
            ),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center
        )
        Text(
            "前往这颗星芒 ›",
            Modifier.clip(RoundedCornerShape(50))
                .clickable(role = Role.Button) { onOpen(hit.memory) }
                .testTag("starmap-companion-open")
                .padding(horizontal = 12.dp, vertical = 6.dp),
            color = StarChampagne,
            style = MaterialTheme.typography.labelMedium.copy(shadow = StarGoldGlowShadow),
            fontWeight = FontWeight.Medium
        )
    }
}
