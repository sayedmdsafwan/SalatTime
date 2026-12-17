package com.safwan.prayertime

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.os.Build
import android.os.SystemClock
import android.util.AttributeSet
import android.view.Choreographer
import android.view.HapticFeedbackConstants
import android.view.View
import androidx.core.content.ContextCompat
import kotlin.math.abs
import kotlin.math.min

/**
 * Native replacement for index.html's `.compass-ring` / `.compass-dial` /
 * `.compass-needle` / `.compass-target` CSS+JS visuals — same look (a
 * circular paper-card ring with an inset paper border, N/E/S/W
 * labels on a rotating dial, a black-and-gold Kaaba needle on a two-tone
 * shaft, and a fixed triangular target marker above the ring), but painted
 * directly by a native Canvas `View` instead of DOM+CSS `transform`.
 *
 * Deliberately does NOT combine a `ValueAnimator` with manual per-frame
 * rotation on the same value — that exact combination (two independent
 * smoothing systems fighting each other) was the bug just fixed on the JS
 * side (see the "Fix stuttery/inaccurate Qibla compass" commit). There is
 * exactly ONE animation system here: [QiblaSensorController] writes a
 * target heading via [setHeading]; a single [Choreographer] frame callback
 * (Android's `requestAnimationFrame` equivalent) eases the painted angle
 * toward that target once per display frame and invalidates. Nothing else
 * touches rotation.
 */
class QiblaCompassView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    // ---- theming ----
    private var isDark = false

    // ---- rotation state (mirrors index.html's attachOrientation state) ----
    // Continuously increasing/decreasing (never wrapped to 0-360) so the
    // needle/dial always ease along the shortest visual path, same reason
    // as the JS version's needleRotation/targetRotation.
    private var needleRotation = 0f
    private var targetRotation = 0f
    private var qiblaBearingDeg = 0f
    private var smoothedHeading: Float? = null
    private var hasReading = false

    // SINGLE time-based smoothing stage (runs once per display frame).
    // The rotation vector is already fused/filtered by the OS, so only light
    // damping is needed: ~36ms for tiny jitter (stays calm), ~12ms for fast
    // turns (snappy, native-grade responsiveness).
    private val tauSlowMs = 36f
    private val tauFastMs = 12f
    private val tauRampDeg = 14f

    // Alignment lock + subtle glow feedback when pointing at Qibla.
    private var isCalibrating = true
    private var isAligned = false
    private var alignGlow = 0f
    private var lastHapticMs = 0L

    private var lastFrameTimeNanos = 0L
    private var running = false
    private var frameScheduled = false

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            frameScheduled = false
            if (!running) return

            val dtMs = if (lastFrameTimeNanos == 0L) 16.7
                else min((frameTimeNanos - lastFrameTimeNanos) / 1_000_000.0, 100.0)
            lastFrameTimeNanos = frameTimeNanos

            var needsInvalidate = false
            var needleSettled = true

            if (hasReading) {
                val delta = shortestDelta(needleRotation, targetRotation)
                if (abs(delta) < 0.02f) {
                    if (delta != 0f) {
                        needleRotation = targetRotation
                        needsInvalidate = true
                    }
                } else {
                    val t = min(abs(delta) / tauRampDeg, 1f)
                    val tauMs = tauSlowMs - (tauSlowMs - tauFastMs) * t
                    val frameFactor = (1.0 - Math.exp(-dtMs / tauMs.toDouble())).toFloat()
                    needleRotation += delta * frameFactor
                    needsInvalidate = true
                    needleSettled = false
                }
            }

            val targetGlow = if (isAligned) 1f else 0f
            val glowDelta = targetGlow - alignGlow
            val glowSettled: Boolean
            if (abs(glowDelta) < 0.005f) {
                if (alignGlow != targetGlow) {
                    alignGlow = targetGlow
                    needsInvalidate = true
                }
                glowSettled = true
            } else {
                val glowFactor = (1.0 - Math.exp(-dtMs / ALIGN_GLOW_TAU_MS)).toFloat()
                alignGlow += glowDelta * glowFactor
                needsInvalidate = true
                glowSettled = false
            }

            if (needsInvalidate) invalidate()

            if (!needleSettled || !glowSettled) {
                scheduleFrameIfNeeded()
            } else {
                // Auto-sleep Choreographer when both needle and glow have converged.
                lastFrameTimeNanos = 0L
            }
        }
    }

    private fun scheduleFrameIfNeeded() {
        if (!running || frameScheduled) return
        frameScheduled = true
        Choreographer.getInstance().postFrameCallback(frameCallback)
    }

    private fun updateAlignmentState() {
        if (!hasReading || isCalibrating) {
            isAligned = false
            return
        }
        val err = abs(shortestDelta(0f, targetRotation))
        if (!isAligned && err <= ALIGN_ENTER_DEG) {
            isAligned = true
            val nowMs = SystemClock.uptimeMillis()
            if (nowMs - lastHapticMs >= ALIGN_HAPTIC_COOLDOWN_MS) {
                lastHapticMs = nowMs
                val feedback = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    HapticFeedbackConstants.CONFIRM
                } else {
                    HapticFeedbackConstants.CLOCK_TICK
                }
                performHapticFeedback(feedback)
            }
        } else if (isAligned && err >= ALIGN_EXIT_DEG) {
            isAligned = false
        }
    }

    /** Called from [QiblaSensorController.Listener.onHeading]. [headingDeg]
     *  is a true compass heading, 0-360. */
    fun setHeading(headingDeg: Float) {
        if (smoothedHeading == null) {
            smoothedHeading = headingDeg
            needleRotation = qiblaBearingDeg - headingDeg
            targetRotation = needleRotation
            hasReading = true
            updateAlignmentState()
            invalidate()
            scheduleFrameIfNeeded()
            return
        }
        // No extra filtering here — easing happens once, per frame, in
        // frameCallback. Just move the target along the shortest path.
        smoothedHeading = headingDeg
        targetRotation += shortestDelta(targetRotation, qiblaBearingDeg - headingDeg)
        hasReading = true
        updateAlignmentState()
        scheduleFrameIfNeeded()
    }

    fun setQiblaBearingDeg(bearing: Float) {
        qiblaBearingDeg = bearing
        val heading = smoothedHeading
        if (hasReading && heading != null) {
            targetRotation += shortestDelta(targetRotation, qiblaBearingDeg - heading)
            updateAlignmentState()
            scheduleFrameIfNeeded()
            invalidate()
        }
    }

    fun setCalibrating(calibrating: Boolean) {
        if (isCalibrating != calibrating) {
            isCalibrating = calibrating
            updateAlignmentState()
            scheduleFrameIfNeeded()
        }
    }

    fun setDarkMode(dark: Boolean) {
        if (isDark != dark) {
            isDark = dark
            refreshColors()
            invalidate()
        }
    }

    /** Resets smoothing/rotation state — call before a fresh [start] so a
     *  reopened Qibla screen doesn't ease in from a stale angle. */
    fun resetHeading() {
        smoothedHeading = null
        hasReading = false
        needleRotation = 0f
        targetRotation = 0f
        isAligned = false
        alignGlow = 0f
        lastHapticMs = 0L
        invalidate()
    }

    fun start() {
        if (running) return
        running = true
        lastFrameTimeNanos = 0L
        scheduleFrameIfNeeded()
    }

    fun stop() {
        running = false
        frameScheduled = false
        lastFrameTimeNanos = 0L
        Choreographer.getInstance().removeFrameCallback(frameCallback)
    }

    private fun shortestDelta(from: Float, to: Float): Float {
        var d = (to - from) % 360f
        if (d > 180f) d -= 360f
        if (d < -180f) d += 360f
        return d
    }

    // ---- drawing ----
    // Colors resolved once per theme change rather than on every onDraw,
    // since ContextCompat.getColor() is a resource-table lookup.
    private var cPaperCard = 0
    private var cPaper = 0
    private var cInk = 0
    private var cMuted = 0
    private var cHair = 0
    private var cBrand = 0
    private val targetPath = Path()
    private val density = resources.displayMetrics.density
    private val fontMetrics = Paint.FontMetrics()
    private val rectShaftMuted = RectF(10.8f, 13f, 13.2f, 21f)
    private val rectShaftAccent = RectF(10.8f, 8f, 13.2f, 13.3f)
    private val rectKaabaBody = RectF(8.6f, 1.5f, 15.4f, 8f)
    private val rectKaabaBand = RectF(8.6f, 3.6f, 15.4f, 5.1f)

    // Cached layout geometry — recomputed only in onSizeChanged() so onDraw()
    // performs zero allocations and zero redundant trig/layout math.
    private var cachedCx = 0f
    private var cachedCy = 0f
    private var cachedRadius = 0f
    private var cachedLabelRadius = 0f
    private var cachedInsetWidth = 0f
    private var cachedSvgSize = 0f
    private var cachedNeedleScale = 1f
    private val cachedRingBorderStroke = 1f * density

    init {
        refreshColors()
    }

    private fun refreshColors() {
        cPaperCard = ContextCompat.getColor(context, if (isDark) R.color.qibla_paper_card_dark else R.color.qibla_paper_card_light)
        cPaper = ContextCompat.getColor(context, if (isDark) R.color.qibla_paper_dark else R.color.qibla_paper_light)
        cInk = ContextCompat.getColor(context, if (isDark) R.color.qibla_ink_dark else R.color.qibla_ink_light)
        cMuted = ContextCompat.getColor(context, if (isDark) R.color.qibla_muted_dark else R.color.qibla_muted_light)
        cHair = ContextCompat.getColor(context, if (isDark) R.color.qibla_hair_dark else R.color.qibla_hair_light)
        cBrand = ContextCompat.getColor(context, R.color.brand)
    }

    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val ringBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = cachedRingBorderStroke
    }
    private val alignGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val insetRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val dialLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private val targetPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val needleShaftMutedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.qibla_needle_shaft_muted)
    }
    private val needleShaftAccentPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.qibla_needle_shaft_accent)
    }
    private val needleKaabaBodyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.qibla_needle_kaaba_body)
    }
    private val needleKaabaBandPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.qibla_needle_kaaba_band)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) {
            cachedRadius = 0f
            return
        }
        val wf = w.toFloat()
        val hf = h.toFloat()
        // Layout mirrors index.html: .compass-target (triangle, 11px tall +
        // 4px margin-bottom) sits above a 260x260 .compass-ring, both
        // centered horizontally — 11+4+260 = 275px total stack height.
        val targetH = hf * (15f / 275f)
        val ringTop = targetH
        // SAFETY_SHRINK leaves deliberate breathing room below the ring so
        // sub-pixel rounding never touches the hint text below it.
        val ringSize = min(wf, hf - ringTop) * SAFETY_SHRINK
        val ringLeft = (wf - ringSize) / 2f
        cachedCx = ringLeft + ringSize / 2f
        cachedCy = ringTop + ringSize / 2f
        cachedRadius = ringSize / 2f
        cachedLabelRadius = cachedRadius * 0.86f
        cachedInsetWidth = cachedRadius * (10f / 130f)
        cachedSvgSize = (cachedRadius * 2f) * (150f / 260f)
        cachedNeedleScale = cachedSvgSize / 24f

        insetRingPaint.strokeWidth = cachedInsetWidth
        dialLabelPaint.textSize = cachedRadius * 0.16f

        val triH = targetH * (11f / 15f)
        val triHalfW = triH * (7f / 11f)
        targetPath.reset()
        targetPath.moveTo(cachedCx - triHalfW, triH)
        targetPath.lineTo(cachedCx + triHalfW, triH)
        targetPath.lineTo(cachedCx, 0f)
        targetPath.close()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (cachedRadius <= 0f) return

        drawTargetMarker(canvas)
        drawRing(canvas)
        drawDial(canvas)
        drawNeedle(canvas)
    }

    private fun drawTargetMarker(canvas: Canvas) {
        targetPaint.color = cBrand
        canvas.drawPath(targetPath, targetPaint)
    }

    private fun drawRing(canvas: Canvas) {
        val cx = cachedCx
        val cy = cachedCy
        val radius = cachedRadius

        ringPaint.color = cPaperCard
        canvas.drawCircle(cx, cy, radius, ringPaint)

        ringBorderPaint.color = cHair
        canvas.drawCircle(cx, cy, radius - cachedRingBorderStroke / 2f, ringBorderPaint)

        // Inset ring: CSS's `inset 0 0 0 10px var(--paper)`.
        insetRingPaint.color = cPaper
        canvas.drawCircle(cx, cy, radius - cachedInsetWidth / 2f, insetRingPaint)

        // Subtle emerald glow halo + crisp highlight border when locked onto Qibla.
        if (alignGlow > 0.005f) {
            alignGlowPaint.color = cBrand
            alignGlowPaint.alpha = (alignGlow * 72f).toInt().coerceIn(0, 255)
            alignGlowPaint.strokeWidth = 6f * density
            canvas.drawCircle(cx, cy, radius - cachedRingBorderStroke / 2f, alignGlowPaint)

            alignGlowPaint.alpha = (alignGlow * 230f).toInt().coerceIn(0, 255)
            alignGlowPaint.strokeWidth = 2.2f * density
            canvas.drawCircle(cx, cy, radius - 1.1f * density, alignGlowPaint)
        }
    }

    private fun drawDial(canvas: Canvas) {
        val cx = cachedCx
        val cy = cachedCy
        // Dial rotates opposite to heading, same derivation as the JS
        // version's targetDialRotation, so N always points true north.
        val dialRotation = needleRotation - qiblaBearingDeg
        canvas.save()
        canvas.rotate(dialRotation, cx, cy)
        for (i in 0..3) {
            val label = CARDINAL_LABELS[i]
            val lx = cx + cachedLabelRadius * CARDINAL_DX[i]
            val ly = cy + cachedLabelRadius * CARDINAL_DY[i]
            canvas.save()
            // Counter-rotate each label so the letters themselves stay
            // upright as the dial spins, matching the CSS version.
            canvas.rotate(-dialRotation, lx, ly)
            val isNorth = i == 0
            dialLabelPaint.color = if (isNorth) cInk else cMuted
            dialLabelPaint.isFakeBoldText = isNorth
            dialLabelPaint.getFontMetrics(fontMetrics)
            canvas.drawText(label, lx, ly - (fontMetrics.ascent + fontMetrics.descent) / 2f, dialLabelPaint)
            canvas.restore()
        }
        canvas.restore()
    }

    private fun drawNeedle(canvas: Canvas) {
        val cx = cachedCx
        val cy = cachedCy
        canvas.save()
        canvas.rotate(needleRotation, cx, cy)
        canvas.translate(cx - cachedSvgSize / 2f, cy - cachedSvgSize / 2f)
        canvas.scale(cachedNeedleScale, cachedNeedleScale)

        // Muted lower shaft.
        canvas.drawRoundRect(rectShaftMuted, 1.2f, 1.2f, needleShaftMutedPaint)
        // Accent upper shaft.
        canvas.drawRect(rectShaftAccent, needleShaftAccentPaint)
        // Kaaba body.
        canvas.drawRoundRect(rectKaabaBody, 0.9f, 0.9f, needleKaabaBodyPaint)
        // Gold band.
        canvas.drawRect(rectKaabaBand, needleKaabaBandPaint)

        canvas.restore()
    }

    companion object {
        // How much smaller than the "ideal" available space the ring is
        // drawn — leaves ~8% breathing room against measurement rounding.
        private const val SAFETY_SHRINK = 0.92f
        private const val ALIGN_ENTER_DEG = 3.0f
        private const val ALIGN_EXIT_DEG = 6.0f
        private const val ALIGN_HAPTIC_COOLDOWN_MS = 600L
        private const val ALIGN_GLOW_TAU_MS = 90.0

        private val CARDINAL_LABELS = arrayOf("N", "E", "S", "W")
        private val CARDINAL_DX = floatArrayOf(0f, 1f, 0f, -1f)
        private val CARDINAL_DY = floatArrayOf(-1f, 0f, 1f, 0f)
    }
}
