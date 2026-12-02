package app.touchai.android

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.PointF
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.view.GestureDetector
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.FrameLayout
import android.widget.ImageView
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

@SuppressLint("ViewConstructor") // Created by the capture service, never inflated from XML.
internal class CornerSwipeView(
    context: Context,
    private val onForwardGesture: (CornerGestureReplay) -> Unit,
    onCapture: () -> Unit,
) : FrameLayout(context) {
    private var tracking = false
    private var triggered = false
    private var handledTap = false
    private var downX = 0f
    private var downY = 0f
    private var downTime = 0L
    private var gestures = setOf(CornerGesture.SwipeUpRight)
    private var corner = GestureCorner.BottomLeft
    private var pendingTap: PointF? = null
    private val touchSlopPx = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private val longPressTimeoutMillis = ViewConfiguration.getLongPressTimeout().toLong()
    private val samples = mutableListOf<CornerTouchSample>()
    private val marker = ImageView(context)
    private val gestureListener = object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(event: MotionEvent) = true
        override fun onSingleTapUp(event: MotionEvent): Boolean {
            if (!tracking || triggered) return false
            if (event.eventTime - downTime >= longPressTimeoutMillis) return false
            handledTap = true
            if (CornerGesture.DoubleTap in gestures) pendingTap = PointF(event.rawX, event.rawY)
            else onForwardGesture(CornerGestureReplay.tap(event.rawX, event.rawY))
            return true
        }
        override fun onSingleTapConfirmed(event: MotionEvent): Boolean {
            pendingTap?.let {
                pendingTap = null
                onForwardGesture(CornerGestureReplay.tap(it.x, it.y))
            }
            return true
        }
        override fun onDoubleTap(event: MotionEvent): Boolean {
            pendingTap = null
            return true
        }
        override fun onDoubleTapEvent(event: MotionEvent): Boolean {
            if (event.actionMasked == MotionEvent.ACTION_UP) triggerCapture()
            return true
        }
        override fun onLongPress(event: MotionEvent) {
            if (CornerGesture.LongPress in gestures) triggerCapture()
        }
    }
    private val detector = GestureDetector(context, gestureListener)

    init {
        layoutDirection = LAYOUT_DIRECTION_LTR
        background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(12).toFloat()
            setColor(Color.rgb(238, 245, 255))
        }
        setOnClickListener {
            performHapticFeedback(HapticFeedbackConstants.CONFIRM)
            onCapture()
        }
        addView(marker.apply {
            setImageResource(R.drawable.ic_arrow_up)
            rotation = 45f
            imageTintList = ColorStateList.valueOf(Color.rgb(63, 127, 232))
            setPadding(dp(5), dp(5), dp(5), dp(5))
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LayoutParams(dp(28), dp(28), Gravity.CENTER))
    }

    fun configure(options: QuickAccessSettings) {
        resetGestureState()
        gestures = options.cornerGestures
        corner = options.gestureCorner
        detector.setIsLongpressEnabled(CornerGesture.LongPress in gestures)
        detector.setOnDoubleTapListener(if (CornerGesture.DoubleTap in gestures) gestureListener else null)
        contentDescription = context.getString(R.string.corner_gesture_description,
            CornerGesture.entries.filter { it in gestures }.joinToString { it.label(corner) })
        alpha = options.cornerOpacityPercent / 100f
        val rotation = gestures.singleOrNull()?.arrowRotation(corner)
        marker.setImageResource(if (rotation == null) R.drawable.ic_spark else R.drawable.ic_arrow_up)
        marker.rotation = rotation ?: 0f
        marker.layoutParams = LayoutParams(dp(28), dp(28), Gravity.CENTER)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        systemGestureExclusionRects = listOf(Rect(0, 0, w, h))
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility != VISIBLE) resetGestureState()
    }

    override fun onDetachedFromWindow() {
        resetGestureState()
        super.onDetachedFromWindow()
    }

    @SuppressLint("ClickableViewAccessibility") // Recognized gestures call performClick through triggerCapture.
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                tracking = true
                triggered = false
                handledTap = false
                downX = event.rawX
                downY = event.rawY
                downTime = event.eventTime
                samples.clear()
                recordSamples(event)
            }
            MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP -> {
                if (tracking && !triggered) recordSamples(event)
            }
            MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_CANCEL -> {
                resetGestureState()
            }
        }
        detector.onTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_UP) {
            if (tracking && !triggered) {
                val density = resources.displayMetrics.density
                val inwardX = (event.rawX - downX) / density * if (corner.onRight) -1f else 1f
                val inwardY = (event.rawY - downY) / density * if (corner.onBottom) -1f else 1f
                if (gestures.any { isCornerCaptureSwipe(it,
                        inwardX, inwardY, event.eventTime - downTime) }) {
                    triggerCapture()
                } else if (!handledTap) {
                    buildCornerGestureReplay(samples, touchSlopPx, longPressTimeoutMillis)?.let(onForwardGesture)
                }
            }
            tracking = false
            handledTap = false
            samples.clear()
        }
        return true
    }

    private fun recordSamples(event: MotionEvent) {
        val offsetX = event.rawX - event.x
        val offsetY = event.rawY - event.y
        for (index in 0 until event.historySize) {
            samples += CornerTouchSample(
                x = event.getHistoricalX(index) + offsetX,
                y = event.getHistoricalY(index) + offsetY,
                timeMillis = event.getHistoricalEventTime(index),
            )
        }
        samples += CornerTouchSample(event.rawX, event.rawY, event.eventTime)
        if (samples.size > MaxRecordedSamples) compactRecordedSamples()
    }

    private fun compactRecordedSamples() {
        val compacted = ArrayList<CornerTouchSample>(samples.size / 2 + 2)
        compacted += samples.first()
        var index = 1
        while (index < samples.lastIndex) {
            compacted += samples[index]
            index += 2
        }
        compacted += samples.last()
        samples.clear()
        samples.addAll(compacted)
    }

    private fun resetGestureState() {
        tracking = false
        handledTap = false
        pendingTap = null
        samples.clear()
    }

    private fun triggerCapture() {
        if (!tracking || triggered) return
        triggered = true
        pendingTap = null
        samples.clear()
        performClick()
    }

    override fun performClick(): Boolean = super.performClick()

    private fun dp(value: Int) = (value * resources.displayMetrics.density).roundToInt()
}

internal data class CornerTouchSample(
    val x: Float,
    val y: Float,
    val timeMillis: Long,
)

internal data class CornerReplayPoint(
    val x: Float,
    val y: Float,
)

internal data class CornerReplayStroke(
    val points: List<CornerReplayPoint>,
    val durationMillis: Long,
)

internal data class CornerGestureReplay(
    val strokes: List<CornerReplayStroke>,
) {
    companion object {
        fun tap(x: Float, y: Float) = CornerGestureReplay(
            strokes = listOf(CornerReplayStroke(listOf(CornerReplayPoint(x, y)), durationMillis = 1L)),
        )
    }
}

private const val MaxRecordedSamples = 2_048
private const val MaxReplayPointsPerStroke = 64
private const val MinReplayPointStepPx = 2f
private const val MinSwipeReplayMillis = 20L
private const val MaxMoveSegmentMillis = 1_000L
private const val MaxHoldReplayMillis = 1_500L
private const val EndHoldThresholdMillis = 100L
private const val MaxEndHoldMillis = 250L
private const val FlingTailWindowMillis = 100L
private const val MinFlingBodyMillis = 80L
private const val MinFlingTailMillis = 25L
private const val MinFlingSpeedRatio = 1.6f
private const val SilentPreHoldGapMillis = 150L

internal fun buildCornerGestureReplay(
    samples: List<CornerTouchSample>,
    touchSlopPx: Float,
    longPressTimeoutMillis: Long,
): CornerGestureReplay? {
    val clean = ArrayList<CornerTouchSample>(samples.size)
    var lastTime = Long.MIN_VALUE
    for (sample in samples) {
        if (!sample.x.isFinite() || !sample.y.isFinite()) continue
        val time = if (lastTime == Long.MIN_VALUE) sample.timeMillis else maxOf(sample.timeMillis, lastTime)
        clean += sample.copy(timeMillis = time)
        lastTime = time
    }
    if (clean.isEmpty()) return null

    val start = clean.first()
    val slop = touchSlopPx.coerceAtLeast(0f)
    val slopSq = slop * slop
    val moveStartIndex = clean.indexOfFirst { distanceSq(start, it) > slopSq }
    val maxHoldMillis = maxOf(MaxHoldReplayMillis, longPressTimeoutMillis + 200L)
    if (moveStartIndex == -1) {
        val totalDuration = (clean.last().timeMillis - start.timeMillis).coerceAtLeast(1L)
        return if (totalDuration >= longPressTimeoutMillis) {
            CornerGestureReplay(
                listOf(
                    CornerReplayStroke(
                        points = listOf(CornerReplayPoint(start.x, start.y)),
                        durationMillis = totalDuration.coerceAtMost(maxHoldMillis),
                    ),
                ),
            )
        } else {
            CornerGestureReplay.tap(clean.last().x, clean.last().y)
        }
    }

    val restRadiusPx = maxOf(2f, slop * 0.25f)
    val restRadiusSq = restRadiusPx * restRadiusPx
    var anchorIndex = 0
    for (index in 1 until moveStartIndex) {
        if (distanceSq(start, clean[index]) <= restRadiusSq) anchorIndex = index
    }
    val firstGap = clean[anchorIndex + 1].timeMillis - clean[anchorIndex].timeMillis
    val nextGap = if (anchorIndex + 2 < clean.size) {
        clean[anchorIndex + 2].timeMillis - clean[anchorIndex + 1].timeMillis
    } else {
        Long.MAX_VALUE
    }
    val silentHold = firstGap > SilentPreHoldGapMillis && nextGap < Long.MAX_VALUE && nextGap * 2 < firstGap
    val motionStartTime = if (silentHold) {
        val estimatedStep = if (nextGap in 1L..32L) nextGap else 16L
        (clean[anchorIndex + 1].timeMillis - estimatedStep).coerceAtLeast(clean[anchorIndex].timeMillis)
    } else {
        clean[anchorIndex].timeMillis
    }
    val preMoveHoldMillis = (motionStartTime - start.timeMillis).coerceAtLeast(0L)

    val end = clean.last()
    var settleStartIndex = clean.lastIndex
    while (settleStartIndex > moveStartIndex && distanceSq(end, clean[settleStartIndex - 1]) <= restRadiusSq) {
        settleStartIndex--
    }
    val postMoveHoldMillis = (end.timeMillis - clean[settleStartIndex].timeMillis).coerceAtLeast(0L)
    val hasEndHold = postMoveHoldMillis >= EndHoldThresholdMillis
    val moveEndIndex = if (hasEndHold) settleStartIndex else clean.lastIndex

    val moveSamples = ArrayList<CornerTouchSample>(moveEndIndex - anchorIndex + 1)
    moveSamples += start.copy(timeMillis = motionStartTime)
    for (index in (anchorIndex + 1)..moveEndIndex) {
        moveSamples += clean[index]
    }
    val moveDuration = (moveSamples.last().timeMillis - moveSamples.first().timeMillis).coerceAtLeast(1L)

    val strokes = mutableListOf<CornerReplayStroke>()
    if (preMoveHoldMillis >= longPressTimeoutMillis) {
        strokes += CornerReplayStroke(
            points = listOf(CornerReplayPoint(start.x, start.y)),
            durationMillis = preMoveHoldMillis.coerceAtMost(maxHoldMillis),
        )
    }

    val flingSplitIndex = if (!hasEndHold && moveDuration > 240L) {
        findFlingSplitIndex(moveSamples, slop)
    } else {
        -1
    }
    if (flingSplitIndex != -1) {
        val bodySamples = moveSamples.subList(0, flingSplitIndex + 1)
        val tailSamples = moveSamples.subList(flingSplitIndex, moveSamples.size)
        val bodyDuration = (bodySamples.last().timeMillis - bodySamples.first().timeMillis)
            .coerceIn(MinSwipeReplayMillis, MaxMoveSegmentMillis)
        val tailDuration = (tailSamples.last().timeMillis - tailSamples.first().timeMillis)
            .coerceIn(MinSwipeReplayMillis, MaxMoveSegmentMillis)
        strokes += CornerReplayStroke(simplifyReplayPoints(bodySamples), bodyDuration)
        strokes += CornerReplayStroke(simplifyReplayPoints(tailSamples), tailDuration)
    } else {
        strokes += CornerReplayStroke(
            points = simplifyReplayPoints(moveSamples),
            durationMillis = moveDuration.coerceIn(MinSwipeReplayMillis, MaxMoveSegmentMillis),
        )
    }

    if (hasEndHold) {
        strokes += CornerReplayStroke(
            points = listOf(strokes.last().points.last()),
            durationMillis = postMoveHoldMillis.coerceIn(EndHoldThresholdMillis, MaxEndHoldMillis),
        )
    }

    return CornerGestureReplay(strokes)
}

private fun findFlingSplitIndex(samples: List<CornerTouchSample>, touchSlopPx: Float): Int {
    if (samples.size < 4) return -1
    val startTime = samples.first().timeMillis
    val endTime = samples.last().timeMillis
    val targetSplitTime = endTime - FlingTailWindowMillis
    var splitIndex = -1
    for (index in 1 until samples.lastIndex) {
        if (samples[index].timeMillis >= targetSplitTime) {
            splitIndex = index
            break
        }
    }
    if (splitIndex <= 0 || splitIndex >= samples.lastIndex) return -1
    val bodyDuration = samples[splitIndex].timeMillis - startTime
    val tailDuration = endTime - samples[splitIndex].timeMillis
    if (bodyDuration < MinFlingBodyMillis || tailDuration < MinFlingTailMillis) return -1
    val bodyDistance = polylineLength(samples, 0, splitIndex)
    val tailDistance = polylineLength(samples, splitIndex, samples.lastIndex)
    if (tailDistance <= touchSlopPx) return -1
    val bodySpeed = bodyDistance / bodyDuration.toFloat()
    val tailSpeed = tailDistance / tailDuration.toFloat()
    return if (tailSpeed > bodySpeed * MinFlingSpeedRatio) splitIndex else -1
}

private fun simplifyReplayPoints(samples: List<CornerTouchSample>): List<CornerReplayPoint> {
    val filtered = ArrayList<CornerReplayPoint>(samples.size)
    val minStepSq = MinReplayPointStepPx * MinReplayPointStepPx
    val first = samples.first()
    filtered += CornerReplayPoint(first.x, first.y)
    var lastKept = first
    for (index in 1 until samples.lastIndex) {
        val sample = samples[index]
        if (distanceSq(lastKept, sample) >= minStepSq) {
            filtered += CornerReplayPoint(sample.x, sample.y)
            lastKept = sample
        }
    }
    val last = samples.last()
    val lastPoint = CornerReplayPoint(last.x, last.y)
    if (filtered.last() != lastPoint) filtered += lastPoint
    if (filtered.size <= MaxReplayPointsPerStroke) return filtered

    val reduced = ArrayList<CornerReplayPoint>(MaxReplayPointsPerStroke)
    val lastIndex = filtered.lastIndex
    for (index in 0 until MaxReplayPointsPerStroke) {
        reduced += filtered[(index * lastIndex) / (MaxReplayPointsPerStroke - 1)]
    }
    return reduced
}

private fun polylineLength(samples: List<CornerTouchSample>, startIndex: Int, endIndex: Int): Float {
    var total = 0f
    for (index in startIndex until endIndex) {
        val dx = samples[index + 1].x - samples[index].x
        val dy = samples[index + 1].y - samples[index].y
        total += hypot(dx, dy)
    }
    return total
}

private fun distanceSq(a: CornerTouchSample, b: CornerTouchSample): Float {
    val dx = b.x - a.x
    val dy = b.y - a.y
    return dx * dx + dy * dy
}

private const val MinCaptureSwipeDistanceDp = 140f
private const val MinDiagonalAxisDp = 56f
private const val MaxDiagonalAxisRatio = 2.5f
private const val MaxCaptureSwipeDurationMillis = 1_500L

internal fun isCornerCaptureSwipe(gesture: CornerGesture, rightDp: Float, upDp: Float, durationMillis: Long): Boolean =
    durationMillis <= MaxCaptureSwipeDurationMillis && when (gesture) {
        CornerGesture.SwipeUpRight -> rightDp >= MinDiagonalAxisDp && upDp >= MinDiagonalAxisDp &&
            rightDp * rightDp + upDp * upDp >= MinCaptureSwipeDistanceDp * MinCaptureSwipeDistanceDp &&
            rightDp <= upDp * MaxDiagonalAxisRatio && upDp <= rightDp * MaxDiagonalAxisRatio
        CornerGesture.SwipeUp -> upDp >= MinCaptureSwipeDistanceDp && abs(rightDp) <= upDp / 3f
        CornerGesture.SwipeRight -> rightDp >= MinCaptureSwipeDistanceDp && abs(upDp) <= rightDp / 3f
        CornerGesture.DoubleTap, CornerGesture.LongPress -> false
    }
