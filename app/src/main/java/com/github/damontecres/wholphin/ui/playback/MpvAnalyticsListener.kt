package com.github.damontecres.wholphin.ui.playback

import com.github.damontecres.wholphin.mpv.MPVLib

class MpvAnalyticsListener(
    private val onBitrateUpdate: (Long, Double) -> Unit,
    private val onDroppedFrameUpdate: (Long) -> Unit,
) : MPVLib.EventObserver {
    private var initialized: Boolean = false

    private var videoBitrate: Long = 0L
    private var audioBitrate: Long = 0L
    private var subBitrate: Long = 0L

    private val average = RollingAverage()

    fun init() {
        videoBitrate = 0
        audioBitrate = 0
        subBitrate = 0
        average.reset()

        if (!initialized) {
            MPVLib.addObserver(this)
            MPVLib.observeProperty("video-bitrate", MPVLib.MpvFormat.MPV_FORMAT_INT64)
            MPVLib.observeProperty("audio-bitrate", MPVLib.MpvFormat.MPV_FORMAT_INT64)
            MPVLib.observeProperty("sub-bitrate", MPVLib.MpvFormat.MPV_FORMAT_INT64)
            MPVLib.observeProperty("frame-drop-count", MPVLib.MpvFormat.MPV_FORMAT_INT64)
        }
        initialized = true
    }

    private fun notifyBitrate() {
        val bitrate = videoBitrate + audioBitrate + subBitrate
        val avg = average.update(bitrate)
        onBitrateUpdate.invoke(bitrate, avg)
    }

    fun release() {
        MPVLib.removeObserver(this)
        initialized = false
    }

    override fun eventProperty(property: String) {
        // no-op
    }

    override fun eventProperty(
        property: String,
        value: Long,
    ) {
//        Timber.v("eventProperty: property=%s, value=%s", property, value)
        when (property) {
            "video-bitrate" -> {
                videoBitrate = value
                notifyBitrate()
            }

            "audio-bitrate" -> {
                audioBitrate = value
                notifyBitrate()
            }

            "sub-bitrate" -> {
                subBitrate = value
                notifyBitrate()
            }

            "frame-drop-count" -> {
                onDroppedFrameUpdate.invoke(value)
            }
        }
    }

    override fun eventProperty(
        property: String,
        value: Boolean,
    ) {
        // no-op
    }

    override fun eventProperty(
        property: String,
        value: String,
    ) {
        // no-op
    }

    override fun eventProperty(
        property: String,
        value: Double,
    ) {
        // no-op
    }

    override fun event(eventId: Int) {
        // no-op
    }

    override fun eventEndFile(
        reason: Int,
        error: Int,
    ) {
        // no-op
    }
}

private class RollingAverage(
    private val numberOfValues: Int = 25,
) {
    private var sum: Long = 0
    private val values = ArrayDeque<Long>(numberOfValues)

    fun update(newValue: Long): Double {
        while (values.size >= numberOfValues) {
            sum -= values.removeFirst()
        }
        values.addLast(newValue)
        sum += newValue
        return sum.toDouble() / values.size
    }

    fun reset() = values.clear()
}
