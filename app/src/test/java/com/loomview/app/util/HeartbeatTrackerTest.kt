package com.loomview.app.util

import com.loomview.app.util.HeartbeatTracker.Step
import org.junit.Assert.assertEquals
import org.junit.Test

class HeartbeatTrackerTest {

    private val timeout = 15_000L

    @Test
    fun firstTickSendsPing() {
        val t = HeartbeatTracker(timeout)
        assertEquals(Step.SEND_PING, t.onTick(0, active = true))
    }

    @Test
    fun answeredPingsNeverReportHang() {
        val t = HeartbeatTracker(timeout)
        var now = 0L
        repeat(20) {
            assertEquals(Step.SEND_PING, t.onTick(now, active = true))
            t.onAck(t.generation)
            now += 5_000
        }
    }

    @Test
    fun unansweredPingIsIdleUntilTimeoutThenHung() {
        val t = HeartbeatTracker(timeout)
        assertEquals(Step.SEND_PING, t.onTick(0, active = true))
        assertEquals(Step.IDLE, t.onTick(5_000, active = true))
        assertEquals(Step.IDLE, t.onTick(14_999, active = true))
        assertEquals(Step.HUNG, t.onTick(15_000, active = true))
    }

    @Test
    fun afterHungTheNextTickStartsFresh() {
        val t = HeartbeatTracker(timeout)
        t.onTick(0, active = true)
        assertEquals(Step.HUNG, t.onTick(20_000, active = true))
        assertEquals(Step.SEND_PING, t.onTick(25_000, active = true))
    }

    @Test
    fun inactiveForgetsOutstandingPingSoPauseIsNotAHang() {
        val t = HeartbeatTracker(timeout)
        assertEquals(Step.SEND_PING, t.onTick(0, active = true))
        // Paused for a long time, then resumed: must start over instead of reporting a hang.
        assertEquals(Step.IDLE, t.onTick(5_000, active = false))
        assertEquals(Step.SEND_PING, t.onTick(600_000, active = true))
        assertEquals(Step.IDLE, t.onTick(605_000, active = true))
    }

    @Test
    fun staleAckFromBeforeAPauseIsIgnored() {
        val t = HeartbeatTracker(timeout)
        t.onTick(0, active = true)
        val oldGeneration = t.generation
        t.onTick(5_000, active = false) // discards the ping, bumps the generation
        assertEquals(Step.SEND_PING, t.onTick(10_000, active = true))
        t.onAck(oldGeneration) // late answer to the forgotten ping: must not clear the new one
        assertEquals(Step.HUNG, t.onTick(25_000, active = true))
    }

    @Test
    fun resetDiscardsOutstandingPing() {
        val t = HeartbeatTracker(timeout)
        t.onTick(0, active = true)
        t.reset()
        assertEquals(Step.SEND_PING, t.onTick(1_000, active = true))
    }
}
