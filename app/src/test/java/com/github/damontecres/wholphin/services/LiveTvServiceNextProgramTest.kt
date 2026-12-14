package com.github.damontecres.wholphin.services

import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.LocalDateTime
import java.util.UUID

class LiveTvServiceNextProgramTest {
    private val now = LocalDateTime.of(2026, 1, 1, 20, 0)
    private val ch1 = UUID.randomUUID()
    private val ch2 = UUID.randomUUID()

    private fun program(
        channel: UUID,
        name: String,
        startOffsetMin: Long,
    ) = BaseItemDto(
        id = UUID.randomUUID(),
        type = BaseItemKind.PROGRAM,
        name = name,
        channelId = channel,
        startDate = now.plusMinutes(startOffsetMin),
        endDate = now.plusMinutes(startOffsetMin + 30),
    )

    @Test
    fun `picks earliest upcoming programme per channel and ignores the current one`() {
        val result =
            pickNextPrograms(
                listOf(
                    program(ch1, "current", -10),
                    program(ch1, "later", 60),
                    program(ch1, "next", 20),
                    program(ch2, "only current", -5),
                ),
                now,
            )
        assertEquals("next", result[ch1]?.name)
        assertNull(result[ch2])
    }
}
