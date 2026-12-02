package app.touchai.android

import org.junit.Assert.*
import org.junit.Test

class CornerSwipeTest {
    @Test fun diagonalSwipesWorkForShortAndFullScreenMotions() {
        assertTrue(isCornerCaptureSwipe(CornerGesture.SwipeUpRight, 100f, 110f, 300))
        assertTrue(isCornerCaptureSwipe(CornerGesture.SwipeUpRight, 320f, 720f, 900))
        assertTrue(isCornerCaptureSwipe(CornerGesture.SwipeUpRight, 650f, 300f, 1_200))
    }

    @Test fun tapsAndSmallMovementsDoNotCapture() {
        CornerGesture.entries.forEach { gesture ->
            assertFalse(isCornerCaptureSwipe(gesture, 0f, 0f, 50))
            assertFalse(isCornerCaptureSwipe(gesture, 35f, 40f, 180))
            assertFalse(isCornerCaptureSwipe(gesture, 70f, 90f, 250))
            assertFalse(isCornerCaptureSwipe(gesture, 0f, 110f, 250))
            assertFalse(isCornerCaptureSwipe(gesture, 110f, 0f, 250))
        }
    }

    @Test fun scrollingOrSwipingInOtherDirectionsDoesNotCapture() {
        assertFalse(isCornerCaptureSwipe(CornerGesture.SwipeUpRight, 0f, 200f, 300))
        assertFalse(isCornerCaptureSwipe(CornerGesture.SwipeUpRight, 200f, 0f, 300))
        assertFalse(isCornerCaptureSwipe(CornerGesture.SwipeUpRight, -100f, 100f, 300))
        assertFalse(isCornerCaptureSwipe(CornerGesture.SwipeUpRight, 100f, -100f, 300))
        assertFalse(isCornerCaptureSwipe(CornerGesture.SwipeUpRight, 45f, 240f, 300))
        assertFalse(isCornerCaptureSwipe(CornerGesture.SwipeUpRight, 240f, 45f, 300))
        assertFalse(isCornerCaptureSwipe(CornerGesture.SwipeUpRight, 60f, 170f, 300))
        assertFalse(isCornerCaptureSwipe(CornerGesture.SwipeUpRight, 170f, 60f, 300))
    }

    @Test fun holdingBeforeDraggingDoesNotCapture() {
        assertFalse(isCornerCaptureSwipe(CornerGesture.SwipeUpRight, 120f, 120f, 2_000))
        assertFalse(isCornerCaptureSwipe(CornerGesture.SwipeUp, 0f, 180f, 2_000))
        assertFalse(isCornerCaptureSwipe(CornerGesture.SwipeRight, 180f, 0f, 2_000))
    }

    @Test fun upwardSwipesAllowDriftButRejectOtherDirections() {
        assertTrue(isCornerCaptureSwipe(CornerGesture.SwipeUp, 0f, 150f, 300))
        assertTrue(isCornerCaptureSwipe(CornerGesture.SwipeUp, -25f, 150f, 300))
        assertFalse(isCornerCaptureSwipe(CornerGesture.SwipeUp, 150f, 0f, 300))
        assertFalse(isCornerCaptureSwipe(CornerGesture.SwipeUp, 100f, 100f, 300))
        assertFalse(isCornerCaptureSwipe(CornerGesture.SwipeUp, 0f, -150f, 300))
    }

    @Test fun rightwardSwipesAllowDriftButRejectOtherDirections() {
        assertTrue(isCornerCaptureSwipe(CornerGesture.SwipeRight, 150f, 0f, 300))
        assertTrue(isCornerCaptureSwipe(CornerGesture.SwipeRight, 150f, -25f, 300))
        assertFalse(isCornerCaptureSwipe(CornerGesture.SwipeRight, 0f, 150f, 300))
        assertFalse(isCornerCaptureSwipe(CornerGesture.SwipeRight, 100f, 100f, 300))
        assertFalse(isCornerCaptureSwipe(CornerGesture.SwipeRight, -150f, 0f, 300))
    }

    @Test fun tapAndHoldChoicesDoNotEnableSwipes() {
        for (gesture in listOf(CornerGesture.DoubleTap, CornerGesture.LongPress)) {
            assertFalse(isCornerCaptureSwipe(gesture, 150f, 0f, 300))
            assertFalse(isCornerCaptureSwipe(gesture, 0f, 150f, 300))
            assertFalse(isCornerCaptureSwipe(gesture, 100f, 100f, 300))
        }
    }

    @Test fun replayBuildsSingleStrokeForQuickSwipe() {
        val replay = buildCornerGestureReplay(
            samples = listOf(
                CornerTouchSample(40f, 2000f, 1000L),
                CornerTouchSample(42f, 1920f, 1040L),
                CornerTouchSample(44f, 1800f, 1080L),
                CornerTouchSample(45f, 1650f, 1120L),
            ),
            touchSlopPx = 24f,
            longPressTimeoutMillis = 400L,
        )!!
        assertEquals(1, replay.strokes.size)
        val stroke = replay.strokes.single()
        assertEquals(120L, stroke.durationMillis)
        assertEquals(CornerReplayPoint(40f, 2000f), stroke.points.first())
        assertEquals(CornerReplayPoint(45f, 1650f), stroke.points.last())
    }

    @Test fun replayTrimsBriefPreMoveHesitationToPreserveFlickSpeed() {
        val replay = buildCornerGestureReplay(
            samples = listOf(
                CornerTouchSample(40f, 2000f, 1000L),
                CornerTouchSample(40f, 1940f, 1266L),
                CornerTouchSample(40f, 1820f, 1282L),
                CornerTouchSample(40f, 1550f, 1340L),
            ),
            touchSlopPx = 24f,
            longPressTimeoutMillis = 400L,
        )!!
        assertEquals(1, replay.strokes.size)
        val stroke = replay.strokes.single()
        assertEquals(90L, stroke.durationMillis)
        assertEquals(CornerReplayPoint(40f, 2000f), stroke.points.first())
        assertEquals(CornerReplayPoint(40f, 1550f), stroke.points.last())
    }

    @Test fun replayPreservesLongPressBeforeDragAsChainedStrokes() {
        val replay = buildCornerGestureReplay(
            samples = listOf(
                CornerTouchSample(40f, 2000f, 1000L),
                CornerTouchSample(41f, 2000f, 1300L),
                CornerTouchSample(40f, 2001f, 1550L),
                CornerTouchSample(40f, 1960f, 1570L),
                CornerTouchSample(40f, 1750f, 1750L),
            ),
            touchSlopPx = 24f,
            longPressTimeoutMillis = 400L,
        )!!
        assertEquals(2, replay.strokes.size)
        assertEquals(listOf(CornerReplayPoint(40f, 2000f)), replay.strokes[0].points)
        assertEquals(550L, replay.strokes[0].durationMillis)
        assertEquals(CornerReplayPoint(40f, 2000f), replay.strokes[1].points.first())
        assertEquals(CornerReplayPoint(40f, 1750f), replay.strokes[1].points.last())
        assertEquals(200L, replay.strokes[1].durationMillis)
    }

    @Test fun replayPreservesStationaryLongPressAndCapsExcessHold() {
        val longPress = buildCornerGestureReplay(
            samples = listOf(
                CornerTouchSample(40f, 2000f, 1000L),
                CornerTouchSample(42f, 2001f, 1650L),
            ),
            touchSlopPx = 24f,
            longPressTimeoutMillis = 400L,
        )!!
        assertEquals(1, longPress.strokes.size)
        assertEquals(650L, longPress.strokes.single().durationMillis)
        assertEquals(listOf(CornerReplayPoint(40f, 2000f)), longPress.strokes.single().points)

        val veryLongPress = buildCornerGestureReplay(
            samples = listOf(
                CornerTouchSample(40f, 2000f, 1000L),
                CornerTouchSample(40f, 2000f, 7000L),
            ),
            touchSlopPx = 24f,
            longPressTimeoutMillis = 400L,
        )!!
        assertEquals(1_500L, veryLongPress.strokes.single().durationMillis)
    }

    @Test fun replayAddsSettleHoldWhenFingerStopsBeforeLift() {
        val replay = buildCornerGestureReplay(
            samples = listOf(
                CornerTouchSample(40f, 2000f, 1000L),
                CornerTouchSample(40f, 1850f, 1080L),
                CornerTouchSample(40f, 1700f, 1160L),
                CornerTouchSample(41f, 1701f, 1340L),
            ),
            touchSlopPx = 24f,
            longPressTimeoutMillis = 400L,
        )!!
        assertEquals(2, replay.strokes.size)
        assertEquals(160L, replay.strokes[0].durationMillis)
        assertEquals(CornerReplayPoint(40f, 1700f), replay.strokes[0].points.last())
        assertEquals(listOf(CornerReplayPoint(40f, 1700f)), replay.strokes[1].points)
        assertEquals(180L, replay.strokes[1].durationMillis)
    }

    @Test fun replaySplitsLateAccelerationToPreserveFlingVelocity() {
        val replay = buildCornerGestureReplay(
            samples = listOf(
                CornerTouchSample(40f, 2000f, 1000L),
                CornerTouchSample(40f, 1960f, 1100L),
                CornerTouchSample(40f, 1920f, 1200L),
                CornerTouchSample(40f, 1880f, 1300L),
                CornerTouchSample(40f, 1720f, 1340L),
                CornerTouchSample(40f, 1500f, 1380L),
            ),
            touchSlopPx = 24f,
            longPressTimeoutMillis = 400L,
        )!!
        assertEquals(2, replay.strokes.size)
        assertEquals(300L, replay.strokes[0].durationMillis)
        assertEquals(80L, replay.strokes[1].durationMillis)
        assertEquals(replay.strokes[0].points.last(), replay.strokes[1].points.first())
        assertEquals(CornerReplayPoint(40f, 1500f), replay.strokes[1].points.last())
    }

    @Test fun replaySimplifiesDensePathsAndKeepsEndpoints() {
        val dense = (0..180).map { i ->
            CornerTouchSample(40f + i * 3f, 2000f - i * 4f, 1000L + i * 2L)
        }
        val replay = buildCornerGestureReplay(dense, touchSlopPx = 24f, longPressTimeoutMillis = 400L)!!
        assertEquals(1, replay.strokes.size)
        val points = replay.strokes.single().points
        assertTrue(points.size <= 64)
        assertEquals(CornerReplayPoint(dense.first().x, dense.first().y), points.first())
        assertEquals(CornerReplayPoint(dense.last().x, dense.last().y), points.last())
    }

    @Test fun replayIgnoresInvalidSamplesAndHandlesTwoPointSlowDrag() {
        assertNull(buildCornerGestureReplay(emptyList(), touchSlopPx = 24f, longPressTimeoutMillis = 400L))
        assertNull(
            buildCornerGestureReplay(
                listOf(CornerTouchSample(Float.NaN, 10f, 1L), CornerTouchSample(10f, Float.POSITIVE_INFINITY, 2L)),
                touchSlopPx = 24f,
                longPressTimeoutMillis = 400L,
            ),
        )
        val slowTwoPoint = buildCornerGestureReplay(
            samples = listOf(
                CornerTouchSample(40f, 2000f, 1000L),
                CornerTouchSample(40f, 1700f, 1300L),
            ),
            touchSlopPx = 24f,
            longPressTimeoutMillis = 400L,
        )!!
        assertEquals(1, slowTwoPoint.strokes.size)
        assertEquals(300L, slowTwoPoint.strokes.single().durationMillis)
    }
}
