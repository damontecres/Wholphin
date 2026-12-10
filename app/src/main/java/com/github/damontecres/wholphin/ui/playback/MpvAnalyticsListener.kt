package com.github.damontecres.wholphin.ui.playback

import com.github.damontecres.wholphin.mpv.MPVLib

class MpvAnalyticsListener(
    private val onBitrateUpdate: (Long) -> Unit,
    private val onDroppedFrameUpdate: (Long) -> Unit,
) : MPVLib.EventObserver {
    private var initialized: Boolean = false

    private var videoBitrate: Long = 0L
    private var audioBitrate: Long = 0L
    private var subBitrate: Long = 0L

    fun init() {
        videoBitrate = 0
        audioBitrate = 0
        subBitrate = 0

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
        onBitrateUpdate.invoke(bitrate)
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
