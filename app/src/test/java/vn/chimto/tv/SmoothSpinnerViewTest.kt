package vn.chimto.tv

import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class SmoothSpinnerViewTest {

    private fun forwardDeltaDeg(prev: Float, next: Float): Float {
        var d = (next - prev) % 360f
        if (d < 0f) d += 360f
        return d
    }

    @Test
    fun `computeArcAngles moves head and tail strictly clockwise at 60fps without phase jumps`() {
        var (prevStart, prevSweep) = SmoothSpinnerView.computeArcAngles(0L)
        for (step in 1..6_000) {
            val t = step * 16L
            val (start, sweep) = SmoothSpinnerView.computeArcAngles(t)
            assertTrue("start out of [0, 360): $start", start in 0f..360f)
            assertTrue("sweep out of [48, 232]: $sweep", sweep in 47.99f..232.01f)

            val tailStep = forwardDeltaDeg(prevStart, start)
            val prevHead = (prevStart + prevSweep) % 360f
            val head = (start + sweep) % 360f
            val headStep = forwardDeltaDeg(prevHead, head)

            assertTrue("tail stalled or jumped at t=$t: delta=$tailStep", tailStep in 2.5f..13.5f)
            assertTrue("head stalled or jumped at t=$t: delta=$headStep", headStep in 2.5f..13.5f)
            assertTrue("sweep jumped at t=$t: prev=$prevSweep cur=$sweep", abs(sweep - prevSweep) < 7.5f)

            prevStart = start
            prevSweep = sweep
        }
    }

    @Test
    fun `computeArcAngles is continuous across carrier wrap boundary`() {
        val (sBefore, wBefore) = SmoothSpinnerView.computeArcAngles(799_992L)
        val (sAfter, wAfter) = SmoothSpinnerView.computeArcAngles(800_008L)
        val tailStep = forwardDeltaDeg(sBefore, sAfter)
        assertTrue("carrier wrap caused phase jump: tailStep=$tailStep", tailStep in 2.5f..13.5f)
        assertTrue("carrier wrap caused sweep jump", abs(wAfter - wBefore) < 7.5f)
    }
}
