package com.github.damontecres.wholphin.services.syncplay

import org.jellyfin.sdk.model.DateTime
import org.junit.Assert
import org.junit.Test
import java.time.Instant
import java.time.LocalDateTime

class TimeSyncTest {
    @Test
    fun `Ticks convert to millis`() {
        Assert.assertEquals(0L, 0L.ticksToMillis())
        Assert.assertEquals(15L, 150_000L.ticksToMillis())
        Assert.assertEquals(1L, 10_001L.ticksToMillis())
        Assert.assertEquals(0L, 4_999L.ticksToMillis())
    }

    @Test
    fun `Millis convert to ticks`() {
        Assert.assertEquals(0L, 0L.millisToTicks())
        Assert.assertEquals(150_000L, 15L.millisToTicks())
        Assert.assertEquals(987_654_321L.millisToTicks(), 9_876_543_210_000L)
    }

    @Test
    fun `Ticks and millis round trip`() {
        val millis = 123_456L
        Assert.assertEquals(millis, millis.millisToTicks().ticksToMillis())
    }

    @Test
    fun `DateTime converts to epoch millis as UTC`() {
        val dateTime = DateTime.of(2026, 1, 1, 12, 30, 45)
        Assert.assertEquals(
            Instant.parse("2026-01-01T12:30:45Z").toEpochMilli(),
            dateTime.toEpochMillis(),
        )
    }

    @Test
    fun `Epoch millis convert to UTC DateTime`() {
        val dateTime = 0L.toDateTime()
        Assert.assertEquals(LocalDateTime.of(1970, 1, 1, 0, 0, 0), dateTime)

        val dateTime2 = Instant.parse("2026-01-01T12:30:45Z").toEpochMilli().toDateTime()
        Assert.assertEquals(DateTime.of(2026, 1, 1, 12, 30, 45), dateTime2)
    }

    @Test
    fun `DateTime round trips with epoch millis`() {
        val epochMillis = 1_767_225_045_000L
        Assert.assertEquals(epochMillis, epochMillis.toDateTime().toEpochMillis())
    }

    @Test
    fun `Measurement computes offset, delay and ping`() {
        val measurement =
            TimeSync.Measurement(
                requestSent = 1_000L,
                requestReceived = 1_050L,
                responseSent = 1_200L,
                responseReceived = 1_250L,
            )
        // No clock offset, 50ms one-way network delay each way, 150ms server processing
        Assert.assertEquals(0.0, measurement.offsetMs, 0.001)
        Assert.assertEquals(100L, measurement.delayMs)
        Assert.assertEquals(50L, measurement.pingMs)
    }

    @Test
    fun `Measurement computes a negative offset when the server clock is behind`() {
        val measurement =
            TimeSync.Measurement(
                requestSent = 1_000L,
                requestReceived = 1_010L,
                responseSent = 1_020L,
                responseReceived = 1_100L,
            )
            // One-way network delays are asymmetric (10ms there, 80ms back), so the server
            // clock appears to lag the local one by 35ms
            Assert.assertEquals(-35.0, measurement.offsetMs, 0.001)
            Assert.assertEquals(90L, measurement.delayMs)
            Assert.assertEquals(45L, measurement.pingMs)
    }
}
