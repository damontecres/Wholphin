package com.github.damontecres.wholphin.services.syncplay

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.extensions.systemApi
import org.jellyfin.sdk.model.DateTime
import timber.log.Timber
import java.time.ZoneOffset
import kotlin.math.roundToLong

/**
 * Converts [org.jellyfin.sdk.model.DateTime] (a [java.time.LocalDateTime] on the JVM, representing
 * UTC server time) to epoch milliseconds
 */
internal fun DateTime.toEpochMillis(): Long = atZone(ZoneOffset.UTC).toInstant().toEpochMilli()

/**
 * Synchronizes the local clock with the server's clock, using the same NTP style algorithm as the
 * Jellyfin web client. The server time is obtained via `GET System/Time`, which returns the server
 * timestamps at request reception and response transmission.
 */
class TimeSync(
    private val api: ApiClient,
    private val scope: CoroutineScope,
) {
    companion object {
        private const val NUMBER_OF_TRACKED_MEASUREMENTS = 8
        private const val POLLING_INTERVAL_GREEDY_MS = 1000L
        private const val POLLING_INTERVAL_LOW_PROFILE_MS = 60_000L
        private const val GREEDY_PING_COUNT = 3
    }

    /**
     * A single round-trip measurement, all times in epoch milliseconds
     */
    data class Measurement(
        val requestSent: Long,
        val requestReceived: Long,
        val responseSent: Long,
        val responseReceived: Long,
    ) {
        /**
         * Offset from the remote clock, in milliseconds (remote - local)
         */
        val offsetMs: Double
            get() = ((requestReceived - requestSent) + (responseSent - responseReceived)) / 2.0

        /**
         * Round-trip delay, in milliseconds
         */
        val delayMs: Long
            get() = (responseReceived - requestSent) - (responseSent - requestReceived)

        /**
         * One-way ping time, in milliseconds
         */
        val pingMs: Long
            get() = delayMs / 2
    }

    private var pingJob: Job? = null
    private var pollingIntervalMs = POLLING_INTERVAL_GREEDY_MS
    private var pings = 0
    private var measurements = mutableListOf<Measurement>()
    private var current: Measurement? = null

    /**
     * Invoked (on [scope] context) each time a new measurement is taken
     */
    var onMeasurement: ((offsetMs: Double, pingMs: Long) -> Unit)? = null

    val isReady: Boolean
        get() = synchronized(this) { current != null }

    /**
     * Current time offset (server - local), in milliseconds
     */
    val timeOffsetMs: Double
        get() = synchronized(this) { current?.offsetMs ?: 0.0 }

    /**
     * Current ping (round-trip / 2), in milliseconds
     */
    val pingMs: Long
        get() = synchronized(this) { current?.pingMs ?: 0L }

    /**
     * Starts polling the server for time measurements. Polls [POLLING_INTERVAL_GREEDY_MS] for the
     * first [GREEDY_PING_COUNT] pings, then slows down to [POLLING_INTERVAL_LOW_PROFILE_MS].
     */
    fun startPolling() {
        if (pingJob?.isActive == true) return
        pingJob =
            scope.launch {
                while (isActive) {
                    delay(pollingIntervalMs)
                    try {
                        pingOnce()
                    } catch (ex: CancellationException) {
                        throw ex
                    } catch (ex: Exception) {
                        Timber.w(ex, "SyncPlay time sync ping failed")
                    }
                    if (pings >= GREEDY_PING_COUNT) {
                        pollingIntervalMs = POLLING_INTERVAL_LOW_PROFILE_MS
                    } else {
                        pings++
                    }
                }
            }
    }

    fun stopPolling() {
        pingJob?.cancel()
        pingJob = null
    }

    /**
     * Resets all measurements and restarts polling in greedy mode
     */
    fun forceUpdate() {
        stopPolling()
        synchronized(this) {
            measurements = mutableListOf()
            current = null
        }
        pings = 0
        pollingIntervalMs = POLLING_INTERVAL_GREEDY_MS
        startPolling()
    }

    fun resetMeasurements() {
        synchronized(this) {
            measurements = mutableListOf()
            current = null
        }
    }

    private suspend fun pingOnce() {
        val requestSent = System.currentTimeMillis()
        val response = api.systemApi.getUtcTime()
        val responseReceived = System.currentTimeMillis()
        val data = response.content
        val measurement =
            Measurement(
                requestSent = requestSent,
                requestReceived = data.requestReceptionTime.toEpochMillis(),
                responseSent = data.responseTransmissionTime.toEpochMillis(),
                responseReceived = responseReceived,
            )
        synchronized(this) {
            measurements.add(measurement)
            if (measurements.size > NUMBER_OF_TRACKED_MEASUREMENTS) {
                measurements.removeAt(0)
            }
            // Use the measurement with the lowest delay
            current = measurements.minByOrNull { it.delayMs }
        }
        onMeasurement?.invoke(measurement.offsetMs, measurement.pingMs)
    }

    /**
     * Converts a remote (server) time to local time, in epoch milliseconds
     */
    fun remoteToLocal(remoteMillis: Long): Long = remoteMillis - timeOffsetMs.toLong()

    /**
     * Converts a local time to remote (server) time, in epoch milliseconds
     */
    fun localToRemote(localMillis: Long): Long = localMillis + timeOffsetMs.toLong()
}

/**
 * Converts 100ns ticks to milliseconds
 */
internal fun Long.ticksToMillis(): Long = (this / 10_000.0).roundToLong()

/**
 * Converts milliseconds to 100ns ticks
 */
internal fun Long.millisToTicks(): Long = this * 10_000L

/**
 * Converts epoch milliseconds to a [org.jellyfin.sdk.model.DateTime] (UTC)
 */
internal fun Long.toDateTime(): DateTime =
    java.time.Instant.ofEpochMilli(this).atZone(ZoneOffset.UTC).toLocalDateTime()
