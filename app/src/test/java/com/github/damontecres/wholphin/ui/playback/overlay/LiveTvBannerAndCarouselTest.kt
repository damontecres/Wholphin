package com.github.damontecres.wholphin.ui.playback.overlay

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.input.key.Key
import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.services.ImageUrlService
import com.github.damontecres.wholphin.ui.LocalImageUrlService
import com.github.damontecres.wholphin.ui.playback.ZapDirection
import com.github.damontecres.wholphin.ui.theme.WholphinTheme
import io.mockk.mockk
import org.jellyfin.sdk.model.UUID
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDateTime

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [30])
class LiveTvBannerAndCarouselTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val mockImageUrlService = mockk<ImageUrlService>(relaxed = true)

    private fun channel(
        num: String,
        name: String,
        programName: String? = null,
    ): BaseItem {
        val now = LocalDateTime.now()
        val program =
            programName?.let {
                BaseItemDto(
                    id = UUID.randomUUID(),
                    type = BaseItemKind.PROGRAM,
                    name = it,
                    startDate = now.minusMinutes(15),
                    endDate = now.plusMinutes(45),
                )
            }
        return BaseItem(
            BaseItemDto(
                id = UUID.randomUUID(),
                type = BaseItemKind.TV_CHANNEL,
                name = name,
                channelNumber = num,
                currentProgram = program,
            ),
            false,
        )
    }

    @Test
    fun `banner shows channel info, tuning indicator, and updates on zap`() {
        val ch1 = channel("101", "BBC One", "Evening News")
        val ch2 = channel("102", "BBC Two", "Nature Doc")
        var current by mutableStateOf(ch1)
        var dir by mutableStateOf(ZapDirection.DOWN_THE_LIST)
        var seq by mutableLongStateOf(1L)
        var tuning by mutableStateOf(true)
        var started by mutableStateOf(false)

        composeRule.setContent {
            CompositionLocalProvider(LocalImageUrlService provides mockImageUrlService) {
                WholphinTheme {
                    LiveTvChannelBanner(
                        channel = current,
                        direction = dir,
                        zapSequence = seq,
                        isTuning = tuning,
                        tuneStarted = started,
                        logoUrlOverride = null,
                    )
                }
            }
        }

        composeRule.onNodeWithText("101").assertIsDisplayed()
        composeRule.onNodeWithText("BBC One").assertIsDisplayed()
        // Countdown phase: the ring shows when the channel will actually switch, no "Tuning…" yet
        composeRule.onNodeWithTag(LiveTvBannerTags.COUNTDOWN).assertIsDisplayed()
        composeRule.onNodeWithTag(LiveTvBannerTags.TUNING).assertDoesNotExist()

        // Countdown elapsed: the stream is being opened
        started = true
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(LiveTvBannerTags.TUNING).assertIsDisplayed()
        composeRule.onNodeWithTag(LiveTvBannerTags.COUNTDOWN).assertDoesNotExist()
        started = false

        // Rolling animation mid-transition: DOWN_THE_LIST
        composeRule.mainClock.autoAdvance = false
        current = ch2
        dir = ZapDirection.DOWN_THE_LIST
        seq = 2L
        tuning = false
        composeRule.mainClock.advanceTimeBy(100)
        composeRule.mainClock.advanceTimeBy(300)
        composeRule.mainClock.autoAdvance = true

        composeRule.onNodeWithText("102").assertIsDisplayed()
        composeRule.onNodeWithText("BBC Two").assertIsDisplayed()
        composeRule.onNodeWithTag(LiveTvBannerTags.TUNING).assertDoesNotExist()
        composeRule.onNodeWithTag(LiveTvBannerTags.COUNTDOWN).assertDoesNotExist()
    }

    @Test
    fun `carousel focus move never tunes and select tunes chosen channel`() {
        val channels =
            listOf(
                channel("1", "Alpha", "Morning Show"),
                channel("2", "Beta", "Midday News"),
                channel("3", "Gamma", "Sports"),
            )
        val selected = mutableListOf<BaseItem>()
        var idleDismissed = false

        composeRule.setContent {
            CompositionLocalProvider(LocalImageUrlService provides mockImageUrlService) {
                WholphinTheme {
                    LiveTvChannelCarouselContent(
                        channels = channels,
                        currentIndex = 0,
                        onSelectChannel = { selected.add(it) },
                        onUserInteraction = {},
                        onIdleTimeout = { idleDismissed = true },
                        logoUrlProvider = { null },
                        idleTimeoutMs = 5_000L,
                    )
                }
            }
        }

        composeRule.onNodeWithTag("${LiveTvCarouselTags.CARD_PREFIX}0").assertIsDisplayed()
        composeRule.onNodeWithTag("${LiveTvCarouselTags.CARD_PREFIX}1").assertIsDisplayed()

        // Moving focus right must NOT tune (guards "no hover-to-tune")
        composeRule.onNodeWithTag("${LiveTvCarouselTags.CARD_PREFIX}0").performKeyInput {
            pressKey(Key.DirectionRight)
        }
        composeRule.waitForIdle()
        assertTrue(selected.isEmpty())

        // Selecting card 1 tunes Beta
        composeRule
            .onNodeWithTag("${LiveTvCarouselTags.CARD_PREFIX}1")
            .performSemanticsAction(SemanticsActions.OnClick)
        composeRule.waitForIdle()
        assertEquals(1, selected.size)
        assertEquals(channels[1].id, selected.first().id)

        // Idle timeout dismisses
        composeRule.mainClock.advanceTimeBy(6_000L)
        assertTrue(idleDismissed)
    }
}
