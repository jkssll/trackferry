package com.trackferry.tv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MotionTest {
    private val motion = Motion()
    private fun runFrames(count: Int, step: Long) = repeat(count) { motion.frame(step) }
    private fun display(hz: Int) = motion.configure(MotionMode.Auto, false, true, hz.toFloat())
    private fun stable(hz: Int) {
        display(hz)
        runFrames(hz * 30, 1_000_000_000L / hz)
        assertEquals("$hz Hz", MotionTier.Full, motion.tier)
    }

    @Test fun steady30Hz() = stable(30)
    @Test fun steady24Hz() = stable(24)
    @Test fun otherOutputs() = listOf(25, 50, 60, 120).forEach(::stable)

    @Test fun aSingleSlowWindowAt60HzDoesNotStick() {
        runFrames(360, 16_666_667L)
        runFrames(120, 40_000_000L)
        assertEquals(MotionTier.Full, motion.tier)
        runFrames(600, 16_666_667L)
        assertEquals(MotionTier.Full, motion.tier)
    }

    @Test fun pauseAndLongGapsSeparateSlowWindows() {
        repeat(6) {
            runFrames(130, 40_000_000L)
            if (it % 2 == 0) motion.interrupt() else motion.frame(2_000_000_000L)
        }
        assertEquals(MotionTier.Full, motion.tier)
    }

    @Test fun modeSwitchDropsOldSamples() {
        runFrames(220, 40_000_000L)
        display(24)
        runFrames(500, 41_666_667L)
        assertEquals(MotionTier.Full, motion.tier)
        display(60)
        runFrames(240, 41_666_667L)
        assertEquals(MotionTier.Reduced, motion.tier)
    }

    @Test fun sustainedSlownessReducesRateAndRecoveryTakesLonger() {
        runFrames(1013, 40_000_000L)
        assertEquals(MotionTier.Reduced, motion.tier)
        runFrames(500, 16_666_667L)
        assertEquals(MotionTier.Reduced, motion.tier)
        runFrames(120, 16_666_667L)
        assertEquals(MotionTier.Full, motion.tier)
    }

    @Test fun severeStallsNeedTwoStagesAndCanRetry() {
        runFrames(120, 100_000_000L)
        assertEquals(MotionTier.Reduced, motion.tier)
        runFrames(70, 100_000_000L)
        assertEquals(MotionTier.Simple, motion.tier)
        motion.interrupt(retry = true)
        assertEquals(MotionTier.Reduced, motion.tier)
        runFrames(800, 16_666_667L)
        assertEquals(MotionTier.Full, motion.tier)
    }

    @Test fun preferencesAndSystemOverride() {
        motion.configure(MotionMode.Auto, true, true, 60f)
        motion.interrupt(retry = true)
        assertEquals(MotionTier.Simple, motion.tier)
        motion.configure(MotionMode.Full, true, true, 60f)
        runFrames(600, 150_000_000L)
        assertEquals(MotionTier.Full, motion.tier)
        for (mode in MotionMode.entries) {
            motion.configure(mode, false, false, 60f)
            assertEquals(MotionTier.Simple, motion.tier)
        }
        motion.configure(MotionMode.Simple, false, true, 60f)
        assertEquals(MotionTier.Simple, motion.tier)
    }

    @Test fun pausedListenersAndLargeGapsNeverAdvanceTheAnimation() {
        val frames = MotionFrames(motion)
        var seconds = 0f
        val tick = MotionFrames.Tick(0L, true) { seconds += it }
        frames.add(tick)
        frames.frame(1L)
        frames.frame(40_000_001L)
        frames.pause()
        frames.frame(5_000_000_001L)
        frames.frame(8_000_000_001L)
        assertEquals(.04f, seconds, .0001f)
        frames.remove(tick)
        repeat(1000) { frames.frame(8_000_000_001L + (it + 1) * 40_000_000L) }
        assertEquals(MotionTier.Full, motion.tier)
        assertEquals(.04f, seconds, .0001f)
    }

    @Test fun fewerDrawsKeepTheSameElapsedTimeAndRecordSpeed() {
        fun play(reduce: Boolean): Pair<StageMotion, Int> {
            val pace = Motion()
            if (reduce) repeat(400) { pace.frame(40_000_000L) }
            val frames = MotionFrames(pace)
            val stage = StageMotion()
            var draws = 0
            frames.add(MotionFrames.Tick(31_000_000L, false) { stage.advance(null, true, it); draws++ })
            for (n in 1..361) frames.frame(n * 16_666_667L)
            return stage to draws
        }
        val (full, before) = play(false)
        val (reduced, after) = play(true)
        assertTrue(after in 1..before / 2)
        assertEquals(full.time, reduced.time, .001f)
        assertEquals(full.angle, reduced.angle, .5f)
    }
}
