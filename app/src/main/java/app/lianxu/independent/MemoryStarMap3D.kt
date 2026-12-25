package app.lianxu.independent

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.acos
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

internal data class StarQuat(val w: Float, val x: Float, val y: Float, val z: Float)

internal data class StarVec3(val x: Float, val y: Float, val z: Float)

internal data class StarProj3D(val sx: Float, val sy: Float, val scale: Float, val depth: Float)

internal data class SpiralDot(val dx: Float, val dy: Float, val size: Float, val warm: Boolean)

internal data class SkyDustPoint(val x: Float, val y: Float, val z: Float, val r: Float, val a: Float)

internal data class SlipStreak(val u: Float, val v: Float, val len: Float, val a: Float)

internal data class BackgroundGalaxySlot(
    val pageIndex: Int,
    val title: String,
    val dir: StarVec3,
    val tilt: Float,
    val scale: Float,
    val isBridged: Boolean,
    val isNeighbor: Boolean,
    val spiral: List<SpiralDot>,
)

internal data class PlacedBackgroundGalaxy(
    val slot: BackgroundGalaxySlot,
    val drawX: Float,
    val drawY: Float,
    val depth: Float,
    val vis: Float,
    val sizePx: Float,
)

internal data class ProjectedSphereStar(
    val star: StarMapStar,
    val proj: StarProj3D,
)

internal val IDENTITY_STAR_QUAT = StarQuat(1f, 0f, 0f, 0f)

internal val INITIAL_STAR_ORIENT: StarQuat = qNorm(
    qMul(qFromAxisAngle(1f, 0f, 0f, 0.16f), qFromAxisAngle(0f, 1f, 0f, 0.14f))
)

internal val ARRIVE_STAR_ORIENT: StarQuat = qNorm(
    qMul(qFromAxisAngle(1f, 0f, 0f, 0.14f), qFromAxisAngle(0f, 1f, 0f, 0.16f))
)

internal const val STAR_SKY_PARALLAX = 0.45f
internal const val STAR_IDLE_DRIFT_RAD = 0.0014f
internal const val MAX_BACKGROUND_GALAXIES = 10

internal fun qMul(a: StarQuat, b: StarQuat): StarQuat = StarQuat(
    w = a.w * b.w - a.x * b.x - a.y * b.y - a.z * b.z,
    x = a.w * b.x + a.x * b.w + a.y * b.z - a.z * b.y,
    y = a.w * b.y - a.x * b.z + a.y * b.w + a.z * b.x,
    z = a.w * b.z + a.x * b.y - a.y * b.x + a.z * b.w,
)

internal fun qNorm(q: StarQuat): StarQuat {
    val len = sqrt(q.w * q.w + q.x * q.x + q.y * q.y + q.z * q.z)
    if (!len.isFinite() || len < 1e-6f) return IDENTITY_STAR_QUAT
    return StarQuat(q.w / len, q.x / len, q.y / len, q.z / len)
}

internal fun qFromAxisAngle(ax: Float, ay: Float, az: Float, angle: Float): StarQuat {
    val half = angle * 0.5f
    val s = sin(half)
    val len = sqrt(ax * ax + ay * ay + az * az)
    if (!len.isFinite() || len < 1e-6f) return IDENTITY_STAR_QUAT
    return StarQuat(cos(half), (ax / len) * s, (ay / len) * s, (az / len) * s)
}

internal fun qRotateVec(q: StarQuat, v: StarVec3): StarVec3 {
    val tx = 2f * (q.y * v.z - q.z * v.y)
    val ty = 2f * (q.z * v.x - q.x * v.z)
    val tz = 2f * (q.x * v.y - q.y * v.x)
    return StarVec3(
        x = v.x + q.w * tx + (q.y * tz - q.z * ty),
        y = v.y + q.w * ty + (q.z * tx - q.x * tz),
        z = v.z + q.w * tz + (q.x * ty - q.y * tx),
    )
}

internal fun normalizeVec3(x: Float, y: Float, z: Float): StarVec3 {
    val len = sqrt(x * x + y * y + z * z)
    if (!len.isFinite() || len < 1e-6f) return StarVec3(0f, 0f, -1f)
    return StarVec3(x / len, y / len, z / len)
}

/** Rotate the sphere perpendicular to the pointer delta with no Euler clamps or gimbal lock. */
internal fun applyTrackballDelta(orient: StarQuat, dxRad: Float, dyRad: Float): StarQuat {
    val speed = hypot(dxRad, dyRad)
    if (!speed.isFinite() || speed < 1e-6f) return orient
    val ax = dyRad / speed
    val ay = -dxRad / speed
    return qNorm(qMul(qFromAxisAngle(ax, ay, 0f, speed), orient))
}

internal fun flightSkyOrientation(startSky: StarQuat, dirX: Float, dirY: Float, fEase: Float): StarQuat {
    val angle = fEase * 0.82f
    if (!angle.isFinite() || angle <= 1e-6f) return startSky
    return qNorm(qMul(qFromAxisAngle(-dirY, dirX, 0f, angle), startSky))
}

/** Single continuous slow -> fast -> slow S-curve (no mid-flight cut). */
internal fun easeInOutQuart(t: Float): Float {
    val c = t.coerceIn(0f, 1f)
    return if (c < 0.5f) 8f * c * c * c * c else 1f - (-2f * c + 2f).pow(4) / 2f
}

/** Analytical normalized velocity derivative of easeInOutQuart: 0 at ends, 1 at t = 0.5. */
internal fun speedInOutQuart(t: Float): Float {
    val c = t.coerceIn(0f, 1f)
    return if (c < 0.5f) 8f * c * c * c else 8f * (1f - c).pow(3)
}

/** Maps normalized 2D/Z star coordinates into a balanced 3D sphere of radius <= 0.96. */
internal fun starSpherePosition(star: StarMapStar): StarVec3 {
    val nx = (star.x - 0.5f) * 2f
    val ny = (star.y - 0.5f) * 2f
    val nz = star.z.coerceIn(-1f, 1f) * 0.92f
    val len = sqrt(nx * nx + ny * ny + nz * nz)
    return if (len > 0.96f) {
        val k = 0.96f / len
        StarVec3(nx * k, ny * k, nz * k)
    } else {
        StarVec3(nx, ny, nz)
    }
}

internal fun projectSphere3D(
    x: Float,
    y: Float,
    z: Float,
    radius: Float,
    camDist: Float,
    fov: Float,
    centerX: Float,
    centerY: Float,
    shiftX: Float = 0f,
    shiftY: Float = 0f,
): StarProj3D? {
    val pz = z * radius + camDist
    if (pz < 2f) return null
    val scale = fov / pz
    return StarProj3D(
        sx = centerX + shiftX + x * radius * scale,
        sy = centerY + shiftY + y * radius * scale,
        scale = scale,
        depth = z,
    )
}

private class StarMulberry32(seed: Int) {
    private var state: Int = seed
    fun next(): Float {
        state += 0x6D2B79F5
        var t = (state xor (state ushr 15)) * (1 or state)
        t = (t + ((t xor (t ushr 7)) * (61 or t))) xor t
        return ((t xor (t ushr 14)).toLong() and 0xFFFFFFFFL).toFloat() / 4294967296f
    }
}

internal fun makeSpiralDots(seed: Int, count: Int = 16): List<SpiralDot> {
    val rnd = StarMulberry32(seed)
    return List(count) { i ->
        val arm = i % 2
        val t = ((i + 1).toFloat() / count).pow(0.72f)
        val angle = arm * PI.toFloat() + t * 3.1f + (rnd.next() - 0.5f) * 0.55f
        SpiralDot(
            dx = cos(angle) * t,
            dy = sin(angle) * t * 0.56f,
            size = 0.75f + (1f - t) * 1.05f,
            warm = i % 3 != 0,
        )
    }
}

internal fun makeSkyDust(count: Int = 52): List<SkyDustPoint> {
    val rnd = StarMulberry32(9911)
    return List(count) {
        val th = rnd.next() * (2f * PI.toFloat())
        val ph = acos(2f * rnd.next() - 1f)
        SkyDustPoint(
            x = sin(ph) * cos(th),
            y = cos(ph),
            z = sin(ph) * sin(th),
            r = 0.55f + rnd.next() * 0.9f,
            a = 0.12f + rnd.next() * 0.28f,
        )
    }
}

internal fun makeSlipStreaks(count: Int = 26): List<SlipStreak> {
    val rnd = StarMulberry32(4242)
    return List(count) {
        SlipStreak(
            u = rnd.next(),
            v = rnd.next(),
            len = 26f + rnd.next() * 58f,
            a = 0.14f + rnd.next() * 0.24f,
        )
    }
}

internal fun selectBackgroundGalaxies(
    pages: List<StarMapPage>,
    anchorPage: Int,
    excludedPages: Set<Int>,
    bridgedPageIndex: Int?,
    maxCount: Int = MAX_BACKGROUND_GALAXIES,
): List<BackgroundGalaxySlot> {
    if (pages.isEmpty() || maxCount <= 0) return emptyList()
    val chosen = mutableListOf<BackgroundGalaxySlot>()
    val used = mutableSetOf<Int>()

    fun addSlot(idx: Int, dir: StarVec3, isBridged: Boolean, isNeighbor: Boolean, scale: Float, tilt: Float) {
        if (idx !in pages.indices || idx in excludedPages || idx in used || chosen.size >= maxCount) return
        used += idx
        chosen += BackgroundGalaxySlot(
            pageIndex = idx,
            title = pages[idx].title,
            dir = normalizeVec3(dir.x, dir.y, dir.z),
            tilt = tilt,
            scale = scale,
            isBridged = isBridged,
            isNeighbor = isNeighbor,
            spiral = makeSpiralDots(idx * 101 + 37, if (isBridged || isNeighbor) 18 else 14),
        )
    }

    val validBridge = bridgedPageIndex?.takeIf { it in pages.indices && it !in excludedPages }
    if (validBridge != null) {
        val isNb = validBridge == anchorPage - 1 || validBridge == anchorPage + 1
        addSlot(validBridge, StarVec3(0.46f, -0.44f, -0.77f), isBridged = true, isNeighbor = isNb, scale = 1.08f, tilt = 22f)
    }
    if (anchorPage - 1 in pages.indices) {
        addSlot(anchorPage - 1, StarVec3(-0.46f, -0.34f, -0.82f), isBridged = false, isNeighbor = true, scale = 1.02f, tilt = -18f)
    }
    if (anchorPage + 1 in pages.indices) {
        val rightDir = if (validBridge != null && validBridge != anchorPage + 1) {
            StarVec3(0.44f, 0.36f, -0.82f)
        } else {
            StarVec3(0.46f, -0.32f, -0.83f)
        }
        addSlot(anchorPage + 1, rightDir, isBridged = false, isNeighbor = true, scale = 1.02f, tilt = 16f)
    }

    val remaining = pages.indices.filter { it !in excludedPages && it !in used }
    val need = (maxCount - chosen.size).coerceAtMost(remaining.size)
    if (need > 0) {
        val golden = (PI * (3.0 - sqrt(5.0))).toFloat()
        val pickedIndices = if (remaining.size <= need) {
            remaining
        } else {
            List(need) { slot ->
                val rawIdx = ((slot.toFloat() * (remaining.size - 1)) / (need - 1).coerceAtLeast(1)).toInt()
                remaining[rawIdx.coerceIn(0, remaining.lastIndex)]
            }.distinct()
        }
        // Deterministic Fibonacci sky dome directions avoiding the dead-center foreground sphere.
        val domeSlots = listOf(
            StarVec3(-0.74f, 0.36f, -0.56f),
            StarVec3(0.76f, 0.24f, -0.60f),
            StarVec3(-0.34f, -0.70f, 0.62f),
            StarVec3(0.38f, -0.68f, 0.62f),
            StarVec3(-0.84f, -0.06f, 0.54f),
            StarVec3(0.84f, -0.08f, 0.54f),
            StarVec3(-0.22f, 0.72f, 0.66f),
            StarVec3(0.36f, 0.56f, -0.74f),
            StarVec3(-0.42f, -0.60f, -0.68f),
            StarVec3(0.18f, 0.74f, -0.64f),
        )
        pickedIndices.forEachIndexed { i, pIdx ->
            val dir = domeSlots.getOrElse(i) {
                val y = 1f - ((i + 0.5f) / need) * 2f
                val r = sqrt((1f - y * y).coerceAtLeast(0f))
                val theta = golden * (i + 3)
                StarVec3(cos(theta) * r, y, sin(theta) * r)
            }
            addSlot(pIdx, dir, isBridged = false, isNeighbor = false, scale = 0.84f + (i % 3) * 0.08f, tilt = ((i * 37) % 90 - 45).toFloat())
        }
    }
    return chosen
}

internal fun projectBackgroundGalaxies(
    slots: List<BackgroundGalaxySlot>,
    skyOrient: StarQuat,
    radius: Float,
    camDist: Float,
    fov: Float,
    centerX: Float,
    centerY: Float,
    density: Float,
): List<PlacedBackgroundGalaxy> {
    val domeR = radius * 1.85f
    val domeCam = camDist * 1.48f
    val domeFov = fov * 1.08f
    return slots.mapNotNull { slot ->
        val r = qRotateVec(skyOrient, slot.dir)
        val p = projectSphere3D(r.x, r.y, r.z, domeR, domeCam, domeFov, centerX, centerY) ?: return@mapNotNull null
        val vis = (0.72f - r.z * 0.55f).coerceIn(0.22f, 1f)
        val baseDp = if (slot.isBridged) 30f else if (slot.isNeighbor) 25f else 19f
        val sizePx = baseDp * density * slot.scale * p.scale * 0.92f
        PlacedBackgroundGalaxy(slot, p.sx, p.sy, r.z, vis, sizePx)
    }.sortedByDescending { it.depth }
}

internal fun DrawScope.drawRing3D(
    rotQ: StarQuat,
    radius: Float,
    camDist: Float,
    fov: Float,
    centerX: Float,
    centerY: Float,
    tiltX: Float,
    tiltZ: Float,
    alpha: Float,
    dashed: Boolean,
    shiftX: Float = 0f,
    shiftY: Float = 0f,
) {
    if (alpha <= 0.008f || radius <= 4f) return
    val segs = 72
    val c1 = cos(tiltX)
    val s1 = sin(tiltX)
    val c2 = cos(tiltZ)
    val s2 = sin(tiltZ)
    val path = Path()
    var started = false
    for (i in 0..segs) {
        val a = (i.toFloat() / segs) * (2f * PI.toFloat())
        val rx = cos(a)
        val rz = sin(a)
        val y1 = -rz * s1
        val z1 = rz * c1
        val x2 = rx * c2 - y1 * s2
        val y2 = rx * s2 + y1 * c2
        val r = qRotateVec(rotQ, StarVec3(x2, y2, z1))
        val p = projectSphere3D(r.x, r.y, r.z, radius, camDist, fov, centerX, centerY, shiftX, shiftY) ?: continue
        if (!started) {
            path.moveTo(p.sx, p.sy)
            started = true
        } else {
            path.lineTo(p.sx, p.sy)
        }
    }
    if (!started) return
    drawPath(
        path = path,
        color = Color(0xFFDAC8A8).copy(alpha = alpha.coerceIn(0f, 1f)),
        style = Stroke(
            width = 0.85.dp.toPx(),
            cap = StrokeCap.Round,
            pathEffect = if (dashed) PathEffect.dashPathEffect(floatArrayOf(3.dp.toPx(), 6.dp.toPx()), 0f) else null,
        ),
    )
}

internal fun DrawScope.drawMiniSpiralGalaxy(
    cx: Float,
    cy: Float,
    rPx: Float,
    tiltDeg: Float,
    tint: Color,
    spiral: List<SpiralDot>,
    alpha: Float,
    isBridged: Boolean,
) {
    if (alpha <= 0.01f || rPx <= 1.5f) return
    val col = if (isBridged) Color(0xFF7EDAFF) else tint
    val haloR = rPx * (if (isBridged) 1.55f else 1.35f)
    translate(cx, cy) {
        rotate(tiltDeg, Offset.Zero) {
            scale(scaleX = 1f, scaleY = 0.58f, pivot = Offset.Zero) {
                drawCircle(
                    brush = Brush.radialGradient(
                        0f to col.copy(alpha = ((if (isBridged) 0.38f else 0.20f) * alpha).coerceIn(0f, 1f)),
                        0.42f to col.copy(alpha = ((if (isBridged) 0.16f else 0.08f) * alpha).coerceIn(0f, 1f)),
                        1f to Color.Transparent,
                        center = Offset.Zero,
                        radius = haloR,
                    ),
                    radius = haloR,
                    center = Offset.Zero,
                )
            }
            for (pt in spiral) {
                val dotColor = if (pt.warm) {
                    Color(0xFFFFF4DE).copy(alpha = ((if (isBridged) 0.76f else 0.44f) * alpha).coerceIn(0f, 1f))
                } else {
                    col.copy(alpha = ((if (isBridged) 0.88f else 0.50f) * alpha).coerceIn(0f, 1f))
                }
                val dotR = (pt.size * (rPx / 26f)).coerceAtLeast(0.7f)
                drawCircle(dotColor, dotR, Offset(pt.dx * rPx, pt.dy * rPx))
            }
            drawCircle(
                Color(0xFFFFFCF5).copy(alpha = ((if (isBridged) 0.90f else 0.52f) * alpha).coerceIn(0f, 1f)),
                (if (isBridged) 2.4f else 1.5f).dp.toPx(),
                Offset.Zero,
            )
        }
    }
}

internal fun DrawScope.drawSlipstreamStreaks(
    streaks: List<SlipStreak>,
    dirX: Float,
    dirY: Float,
    streakOffset: Float,
    fSpeed: Float,
) {
    if (fSpeed <= 0.02f) return
    val w = size.width
    val h = size.height
    if (w <= 1f || h <= 1f) return
    val strokeW = 1.15.dp.toPx()
    for (st in streaks) {
        val rawX = (st.u * w - dirX * streakOffset) % w
        val rawY = (st.v * h - dirY * streakOffset) % h
        val sx = if (rawX < 0f) rawX + w else rawX
        val sy = if (rawY < 0f) rawY + h else rawY
        val ex = sx - dirX * st.len * density * fSpeed
        val ey = sy - dirY * st.len * density * fSpeed
        drawLine(
            brush = Brush.linearGradient(
                0f to Color(0xFFC4ECFF).copy(alpha = (st.a * fSpeed).coerceIn(0f, 1f)),
                1f to Color(0xFF78C8FF).copy(alpha = 0f),
                start = Offset(sx, sy),
                end = Offset(ex, ey),
            ),
            start = Offset(sx, sy),
            end = Offset(ex, ey),
            strokeWidth = strokeW,
            cap = StrokeCap.Round,
        )
    }
}

internal fun DrawScope.drawBridgePortalBeam(
    start: Offset,
    end: Offset,
    phase: Float,
    motion: Boolean,
    reveal: Float,
) {
    val r = reveal.coerceIn(0f, 1f)
    if (r <= 0.04f) return
    val control = Offset((start.x + end.x) * 0.5f, minOf(start.y, end.y) - 22.dp.toPx())
    val path = Path().apply {
        moveTo(start.x, start.y)
        quadraticTo(control.x, control.y, end.x, end.y)
    }
    drawPath(path, Color(0xFF6ED4FF).copy(alpha = 0.18f * r), style = Stroke(4.4.dp.toPx(), cap = StrokeCap.Round))
    val dashOffset = if (motion) -phase * 28f * 16f else 0f
    drawPath(
        path,
        Brush.linearGradient(
            0f to Color(0xFFF4D8A2).copy(alpha = 0.92f * r),
            0.5f to Color(0xFF80DAFF).copy(alpha = 0.88f * r),
            1f to Color(0xFF80DAFF).copy(alpha = 0.78f * r),
            start = start,
            end = end,
        ),
        style = Stroke(
            width = 1.3.dp.toPx(),
            cap = StrokeCap.Round,
            pathEffect = PathEffect.dashPathEffect(floatArrayOf(5.dp.toPx(), 4.dp.toPx()), dashOffset),
        ),
    )
    val bt = if (motion) ((phase * 4.2f) % 1f) else 0.52f
    val u = 1f - bt
    val bx = u * u * start.x + 2f * u * bt * control.x + bt * bt * end.x
    val by = u * u * start.y + 2f * u * bt * control.y + bt * bt * end.y
    val beadR = 7.dp.toPx()
    drawCircle(
        Brush.radialGradient(
            0f to Color.White.copy(alpha = 0.95f * r),
            0.45f to Color(0xFF78DAFF).copy(alpha = 0.65f * r),
            1f to Color.Transparent,
            center = Offset(bx, by),
            radius = beadR,
        ),
        radius = beadR,
        center = Offset(bx, by),
    )
}

internal fun projectForegroundSphere(
    stars: List<StarMapStar>,
    rotQ: StarQuat,
    radius: Float,
    camDist: Float,
    fov: Float,
    centerX: Float,
    centerY: Float,
    shiftX: Float = 0f,
    shiftY: Float = 0f,
): List<ProjectedSphereStar> = stars.mapNotNull { star ->
    val sphere = starSpherePosition(star)
    val rotated = qRotateVec(rotQ, sphere)
    val proj = projectSphere3D(rotated.x, rotated.y, rotated.z, radius, camDist, fov, centerX, centerY, shiftX, shiftY)
        ?: return@mapNotNull null
    ProjectedSphereStar(star, proj)
}

internal fun DrawScope.drawProjectedSphere(
    projected: List<ProjectedSphereStar>,
    memoryById: Map<String, StoredMemory>,
    selectedId: String?,
    scaleMul: Float,
    opacity: Float,
    phase: Float,
    motion: Boolean,
    starColorOf: (MemoryCategory) -> Color,
    hashUnitOf: (String) -> Float,
    drawStar: DrawScope.(Offset, Float, Color, Boolean, Float) -> Unit,
) {
    if (opacity <= 0.015f) return
    val byId = projected.associateBy { it.star.memoryId }
    val selItem = selectedId?.let { byId[it] }
    val nbSet = selItem?.star?.neighborIds?.toSet().orEmpty()

    if (selItem != null && opacity > 0.12f) {
        val selPos = Offset(selItem.proj.sx, selItem.proj.sy)
        for ((idx, nId) in selItem.star.neighborIds.withIndex()) {
            val nb = byId[nId] ?: continue
            val nbPos = Offset(nb.proj.sx, nb.proj.sy)
            val mx = (selPos.x + nbPos.x) * 0.5f
            val my = (selPos.y + nbPos.y) * 0.5f - 14.dp.toPx()
            val depthAlpha = ((0.34f + 0.46f * (1f - (nb.proj.depth + 1f) * 0.5f)) * opacity).coerceIn(0f, 1f)
            val path = Path().apply {
                moveTo(selPos.x, selPos.y)
                quadraticTo(mx, my, nbPos.x, nbPos.y)
            }
            drawPath(path, Color(0xFFF0D6A2).copy(alpha = depthAlpha), style = Stroke(1.25.dp.toPx(), cap = StrokeCap.Round))
            val pt = if (motion) ((phase * 3.2f + idx * 0.23f) % 1f) else (0.38f + (idx % 3) * 0.18f)
            val u = 1f - pt
            val qx = u * u * selPos.x + 2f * u * pt * mx + pt * pt * nbPos.x
            val qy = u * u * selPos.y + 2f * u * pt * my + pt * pt * nbPos.y
            drawCircle(Color(0xFFFFF6E0).copy(alpha = (0.85f * opacity).coerceIn(0f, 1f)), 1.8.dp.toPx(), Offset(qx, qy))
        }
    }

    val sortedBackToFront = projected.sortedByDescending { it.proj.depth }
    val sizeScale = scaleMul.coerceAtLeast(0.45f)
    for (item in sortedBackToFront) {
        val star = item.star
        val p = item.proj
        val memory = memoryById[star.memoryId]
        val color = memory?.category?.let(starColorOf) ?: Color(0xFFD2DCF2)
        val core = memory?.core == true
        val isSel = star.memoryId == selectedId
        val isNb = star.memoryId in nbSet
        val hash = hashUnitOf("sz-${star.memoryId}")
        val frontness = (1f - (p.depth + 0.85f) * 0.44f).coerceIn(0.24f, 1f)
        val breath = if (motion) 0.95f + 0.05f * sin(2f * PI.toFloat() * (phase * 2.6f + hash * 2f)) else 1f
        val baseDp = when {
            isSel -> if (core) 6.2f else 5.5f
            isNb -> if (core) 4.9f else 4.1f
            core -> 4.3f
            else -> 2.4f + hash * 1.15f
        }
        val sizePx = baseDp.dp.toPx() * (0.64f + frontness * 0.76f) * sizeScale * breath
        val alpha = (when {
            isSel -> 1f
            isNb -> maxOf(0.72f, frontness)
            selectedId != null -> frontness * 0.56f
            else -> frontness * 0.92f
        }) * opacity
        if (alpha <= 0.02f) continue
        val pos = Offset(p.sx, p.sy)
        if (isSel) {
            val ringR = (14.5f + if (motion) sin(2f * PI.toFloat() * phase * 2.5f) * 1.1f else 0f).dp.toPx() * sizeScale
            drawCircle(Color(0xFFF9E4B7).copy(alpha = (0.38f * opacity).coerceIn(0f, 1f)), ringR, pos, style = Stroke(0.75.dp.toPx()))
        }
        drawStar(pos, sizePx, color, core || isSel, alpha)
    }
}
