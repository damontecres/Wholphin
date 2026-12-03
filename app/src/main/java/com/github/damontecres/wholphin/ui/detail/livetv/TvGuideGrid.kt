package com.github.damontecres.wholphin.ui.detail.livetv

import android.text.format.DateUtils
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.FocusInteraction
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Surface
import androidx.tv.material3.SurfaceDefaults
import androidx.tv.material3.Text
import com.github.damontecres.wholphin.R
import com.github.damontecres.wholphin.preferences.LiveTvPreferences
import com.github.damontecres.wholphin.preferences.UserPreferences
import com.github.damontecres.wholphin.ui.components.CircularProgress
import com.github.damontecres.wholphin.ui.components.DialogItem
import com.github.damontecres.wholphin.ui.components.DialogParams
import com.github.damontecres.wholphin.ui.components.DialogPopup
import com.github.damontecres.wholphin.ui.components.ErrorMessage
import com.github.damontecres.wholphin.ui.components.ExpandableFaButton
import com.github.damontecres.wholphin.ui.components.HeaderUtils
import com.github.damontecres.wholphin.ui.components.LoadingPage
import com.github.damontecres.wholphin.ui.data.RowColumn
import com.github.damontecres.wholphin.ui.launchIO
import com.github.damontecres.wholphin.ui.rememberPosition
import com.github.damontecres.wholphin.ui.tryRequestFocus
import com.github.damontecres.wholphin.util.LoadingState
import eu.wewox.programguide.ProgramGuide
import eu.wewox.programguide.ProgramGuideDimensions
import eu.wewox.programguide.ProgramGuideItem
import eu.wewox.programguide.rememberSaveableProgramGuideState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import timber.log.Timber
import java.time.Duration
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.math.abs
import kotlin.math.floor

@Composable
fun TvGuideGrid(
    preferences: UserPreferences,
    onRowPosition: (Int) -> Unit,
    modifier: Modifier = Modifier,
    viewModel: LiveTvViewModel = hiltViewModel(),
) {
    val scope = rememberCoroutineScope()
    val state by viewModel.state.collectAsState()
    val preferences by viewModel.preferences.data.collectAsState(preferences.appPreferences)
    val tvPrefs = preferences.interfacePreferences.liveTvPreferences
    var showViewOptions by remember { mutableStateOf(false) }
    var showChannelDialog by remember { mutableStateOf<Pair<Int, TvChannel>?>(null) }

    when (val st = state.loading) {
        is LoadingState.Error -> {
            ErrorMessage(st, modifier)
        }

        LoadingState.Pending,
        -> {
            LoadingPage(modifier)
        }

        LoadingState.Loading,
        LoadingState.Success,
        -> {
            val context = LocalContext.current
            val programDialogState =
                viewModel.programDialogState
                    .collectAsState()
                    .value.loading

            var showItemDialog by remember { mutableStateOf<Int?>(null) }
            val focusRequester = remember { FocusRequester() }
            val buttonFocusRequester = remember { FocusRequester() }
            LaunchedEffect(Unit) {
                focusRequester.tryRequestFocus()
            }
            GuideTimeKeeper(onCheckTime = { viewModel.onGuideShown(appResumed = it) })
            var focusedPosition by rememberPosition(0, 0)
            val focusedProgram =
                remember(focusedPosition, state.programs) {
                    focusedPosition.let {
                        val channelId = state.channels.getOrNull(it.row)?.id
                        state.programs.programsByChannel[channelId]?.getOrNull(it.column)
                    }
                }
            Column(
                verticalArrangement = Arrangement.spacedBy(4.dp),
                modifier = modifier,
            ) {
                if (state.channels.isEmpty()) {
                    ErrorMessage("Live TV is enabled, but no channels were found.", null)
                } else {
                    AnimatedVisibility(
                        visible = tvPrefs.showHeader,
                        enter = expandVertically(),
                        exit = shrinkVertically(),
                    ) {
                        TvGuideHeader(
                            program = focusedProgram,
                            modifier =
                                Modifier
                                    .padding(
                                        top = HeaderUtils.topPadding,
                                        bottom = 0.dp,
                                        start = HeaderUtils.startPadding,
                                    ).fillMaxHeight(.30f),
                        )
                    }
                    AnimatedVisibility(
                        focusedPosition.row < 1,
                        enter = expandVertically(),
                        exit = shrinkVertically(),
                    ) {
                        ExpandableFaButton(
                            title = R.string.view_options,
                            iconStringRes = R.string.fa_sliders,
                            onClick = { showViewOptions = true },
                            modifier =
                                Modifier
                                    .padding(start = tvGuideDimensions.channelWidth)
                                    .focusRequester(buttonFocusRequester),
                        )
                    }
                    TvGuideGridContent(
                        preferences = tvPrefs,
                        refreshing = state.refreshing,
                        channels = state.channels,
                        programs = state.programs,
                        channelProgramCount = state.channelProgramCount,
                        guideTimes = state.guideTimes,
                        onClickChannel = { index, channel ->
                            showChannelDialog = index to channel
                        },
                        onFocus = {
                            focusedPosition = it
                            onRowPosition.invoke(it.row)
                            viewModel.onFocusChannel(it)
                        },
                        onClickProgram = { index, program ->
                            if (program.isFake) {
                                val now = LocalDateTime.now()
                                if (now.isAfter(program.start) && now.isBefore(program.end)) {
                                    viewModel.watchChannel(program.channelId)
                                } else {
                                    Toast
                                        .makeText(
                                            context,
                                            "No guide data found!",
                                            Toast.LENGTH_SHORT,
                                        ).show()
                                }
                            } else {
                                viewModel.fetchProgramForDialog(program.id)
                                showItemDialog = index
                            }
                        },
                        focusRequester = focusRequester,
                        modifier =
                            Modifier
                                .fillMaxSize()
                                .background(MaterialTheme.colorScheme.background),
                        jumpToRow = state.jumpToRow,
                        onJump = viewModel::onJumpHandled,
                    )
                }
            }
            if (showItemDialog != null) {
                val onDismissRequest = { showItemDialog = null }
                ProgramDialog(
                    state = programDialogState,
                    canRecord = true,
                    onDismissRequest = onDismissRequest,
                    onWatch = {
                        onDismissRequest.invoke()
                        val channelId = it.data.channelId
                        if (channelId != null) {
                            viewModel.watchChannel(channelId)
                        } else {
                            Toast
                                .makeText(context, "Program has no channel ID", Toast.LENGTH_LONG)
                                .show()
                        }
                    },
                    onRecord = { program, series ->
                        viewModel.record(
                            programId = program.id,
                            series = series,
                        )
                        onDismissRequest.invoke()
                    },
                    onCancelRecord = { program, series ->
                        viewModel.cancelRecording(
                            series = series,
                            timerId = if (series) program.data.seriesTimerId else program.data.timerId,
                        )
                        onDismissRequest.invoke()
                    },
                )
            }
        }
    }
    if (showViewOptions) {
        LiveTvViewOptionsDialog(
            preferences = preferences,
            onDismissRequest = { showViewOptions = false },
            onViewOptionsChange = { newPrefs ->
                scope.launchIO {
                    viewModel.preferences.updateData {
                        newPrefs
                    }
                }
            },
        )
    }
    showChannelDialog?.let { (index, channel) ->
        val watchLiveStr = stringResource(R.string.watch_live)
        val dialogItems =
            remember {
                listOf(
                    DialogItem(
                        watchLiveStr,
                        Icons.Default.PlayArrow,
                        dismissOnClick = true,
                    ) {
                        viewModel.watchChannel(channel.id)
                    },
                    DialogItem(
                        text = if (channel.favorite) R.string.remove_favorite else R.string.add_favorite,
                        iconStringRes = R.string.fa_heart,
                        iconColor = if (channel.favorite) Color.Red else Color.Unspecified,
                        dismissOnClick = true,
                    ) {
                        viewModel.toggleFavorite(index, channel)
                    },
                )
            }
        DialogPopup(
            onDismissRequest = { showChannelDialog = null },
            params = DialogParams(false, channel.name ?: "", dialogItems),
            elevation = 3.dp,
        )
    }
}

val tvGuideDimensions =
    ProgramGuideDimensions(
        timelineHourWidth = 240.dp,
        timelineHeight = 32.dp,
        channelWidth = 120.dp,
        channelHeight = 64.dp,
        currentTimeWidth = 2.dp,
    )

/**
 * Where focus is in the guide
 *
 * @property row The focused channel row
 * @property programStart Start time of the focused program, which identifies it within the row. Indices into the program
 * list can't be used because they change whenever programs for a different range of channels are loaded.
 * @property anchorHours The time, in hours after the guide start, that the user picked by moving left/right. Moving
 * up/down keeps it, so focus stays at the same time instead of drifting with long or short programs.
 * @property onChannel Whether the channel column has focus instead of a program
 */
data class GuideFocus(
    val row: Int,
    val programStart: LocalDateTime?,
    val anchorHours: Float,
    val onChannel: Boolean,
)

/**
 * End of a program in hours after the guide start, as laid out in the guide
 *
 * Uses the duration to account for daylight savings switches, eg a 1:30am-1:00am show
 */
val TvProgram.guideEndHours: Float get() = startHours + abs(endHours - startHours)

/**
 * Returns the index of the program showing at [hours] after the guide start, or the closest one
 */
fun List<TvProgram>.indexAtTime(hours: Float): Int {
    if (isEmpty()) return -1
    val index = indexOfFirst { hours >= it.startHours && hours < it.guideEndHours }
    return when {
        index >= 0 -> index
        hours < first().startHours -> 0
        else -> indexOfLast { it.startHours <= hours }.coerceAtLeast(0)
    }
}

/**
 * Returns an interaction source that tells a cell to draw itself focused while [highlighted]
 *
 * Guide cells can't hold focus themselves: the guide's lazy layout drops an item when its index changes, which happens
 * to every channel cell when more programs load, and focus would fall out of the guide. So the guide holds focus and
 * highlights a cell instead.
 */
@Composable
internal fun rememberHighlight(highlighted: Boolean): MutableInteractionSource {
    val interactionSource = remember { MutableInteractionSource() }
    LaunchedEffect(highlighted) {
        if (highlighted) {
            // A cell that just appeared isn't listening yet, so wait a frame or it misses this
            withFrameNanos { }
            val focus = FocusInteraction.Focus()
            interactionSource.emit(focus)
            try {
                awaitCancellation()
            } finally {
                interactionSource.tryEmit(FocusInteraction.Unfocus(focus))
            }
        }
    }
    return interactionSource
}

@Composable
fun TvGuideGridContent(
    preferences: LiveTvPreferences,
    refreshing: Boolean,
    channels: List<TvChannel>,
    programs: FetchedPrograms,
    channelProgramCount: Map<UUID, Int>,
    guideTimes: List<LocalDateTime>,
    onClickChannel: (Int, TvChannel) -> Unit,
    onClickProgram: (Int, TvProgram) -> Unit,
    onFocus: (RowColumn) -> Unit,
    focusRequester: FocusRequester,
    modifier: Modifier = Modifier,
    jumpToRow: Int? = null,
    onJump: () -> Unit = {},
) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val state = rememberSaveableProgramGuideState()
    val guideStart = remember(guideTimes) { guideTimes.first() }
    val hourWidthPx = with(density) { tvGuideDimensions.timelineHourWidth.toPx() }
    val channelWidthPx = with(density) { tvGuideDimensions.channelWidth.toPx() }

    fun nowHours() = hoursBetween(guideStart, LocalDateTime.now())

    // For each channel row, the index in programs.programs of its first program, or -1 if not loaded
    val rowOffsets =
        remember(channels, programs) {
            val firstIndex = HashMap<UUID, Int>()
            programs.programs.forEachIndexed { index, program -> firstIndex.putIfAbsent(program.channelId, index) }
            IntArray(channels.size) { row -> firstIndex[channels[row].id] ?: -1 }
        }

    fun rowPrograms(row: Int): List<TvProgram> {
        val offset = rowOffsets.getOrElse(row) { -1 }
        if (offset < 0) return emptyList()
        val count = channelProgramCount[channels[row].id] ?: 0
        return programs.programs.subList(
            offset.coerceAtMost(programs.programs.size),
            (offset + count).coerceAtMost(programs.programs.size),
        )
    }

    var focus by remember { mutableStateOf(GuideFocus(0, null, nowHours(), false)) }
    val focusedProgramIndex =
        remember(focus, rowOffsets, programs) {
            if (focus.onChannel) {
                -1
            } else {
                val rowPrograms = rowPrograms(focus.row)
                val column =
                    focus.programStart
                        ?.let { start -> rowPrograms.indexOfFirst { it.start == start } }
                        ?.takeIf { it >= 0 }
                        ?: rowPrograms.indexAtTime(focus.anchorHours)
                if (column < 0) -1 else rowOffsets[focus.row] + column
            }
        }
    val focusedColumn =
        if (focusedProgramIndex < 0) 0 else focusedProgramIndex - rowOffsets[focus.row]
    var guideFocused by remember { mutableStateOf(false) }

    LaunchedEffect(focus.row, focusedColumn) {
        onFocus.invoke(RowColumn(focus.row, focusedColumn))
    }

    // Scroll so the focused row is centered and the focused time is visible. Again if the guide's height changes, eg
    // the tabs above it hiding after moving off the first row
    val viewportHeight by remember { derivedStateOf { state.minaBoxState.translate?.viewportHeight } }
    LaunchedEffect(focus, focusedProgramIndex, viewportHeight) {
        val row = focus.row
        if (row !in channels.indices) return@LaunchedEffect
        val translate = state.minaBoxState.translate ?: return@LaunchedEffect
        val y = state.positionProvider.getChannelPosition(row, Alignment.CenterVertically)
        var x = translate.x
        val program = programs.programs.getOrNull(focusedProgramIndex)
        if (program != null) {
            val anchor = focus.anchorHours.coerceIn(program.startHours, program.guideEndHours)
            val programX = state.positionProvider.getProgramOffset(focusedProgramIndex, Alignment.TopStart).x
            val anchorX = programX + (anchor - program.startHours) * hourWidthPx
            val visibleWidth = translate.viewportWidth - channelWidthPx
            if (anchorX < translate.x || anchorX > translate.x + visibleWidth - hourWidthPx / 4) {
                // Show the anchor's half hour at the start
                val halfHour = floor(anchor * 2) / 2
                x = programX + (halfHour - program.startHours) * hourWidthPx
            }
        }
        try {
            state.minaBoxState.animateTo(x, y)
        } catch (ex: CancellationException) {
            throw ex
        } catch (ex: Exception) {
            Timber.e(ex, "Couldn't scroll to row %s", row)
        }
    }

    // When the guide reloads from a later start, keep focus at the same clock time, or now if that has passed
    var previousGuideStart by remember { mutableStateOf(guideStart) }
    LaunchedEffect(guideStart) {
        val previous = previousGuideStart
        if (previous != guideStart) {
            previousGuideStart = guideStart
            val anchor = focus.anchorHours - hoursBetween(previous, guideStart)
            focus = focus.copy(programStart = null, anchorHours = anchor.coerceAtLeast(nowHours()))
        }
    }

    // Go to the current time on a channel. If its programs aren't loaded yet, the program is highlighted once they are
    LaunchedEffect(jumpToRow) {
        val row = jumpToRow ?: return@LaunchedEffect
        if (row in channels.indices) focus = GuideFocus(row, null, nowHours(), false)
        onJump.invoke()
    }

    BackHandler(focus.row > 0) {
        focus = GuideFocus(0, null, nowHours(), false)
    }

    // Back goes to the program airing now, then to the top
    val nowColumn = rowPrograms(focus.row).indexAtTime(nowHours())
    BackHandler(!focus.onChannel && focusedProgramIndex >= 0 && focusedColumn != nowColumn) {
        focus = GuideFocus(focus.row, null, nowHours(), false)
    }

    /**
     * Handles D-pad navigation in the guide instead of the default, which picks whatever is physically closest. That
     * drifts in time with long programs and escapes the guide when the next row isn't on screen yet.
     */
    fun onKeyEvent(event: KeyEvent): Boolean {
        val current = focus
        if (event.key == Key.DirectionCenter || event.key == Key.Enter || event.key == Key.NumPadEnter) {
            // Click on release, like the rest of the app, so the release doesn't reach a dialog this opens
            if (event.type == KeyEventType.KeyUp) {
                if (current.onChannel || focusedProgramIndex < 0) {
                    channels.getOrNull(current.row)?.let { onClickChannel.invoke(current.row, it) }
                } else {
                    programs.programs.getOrNull(focusedProgramIndex)?.let {
                        onClickProgram.invoke(focusedProgramIndex, it)
                    }
                }
            }
            return true
        }
        if (event.type != KeyEventType.KeyDown) return false
        return when (event.key) {
            Key.DirectionDown, Key.DirectionUp -> {
                val row = current.row + if (event.key == Key.DirectionDown) 1 else -1
                when {
                    // Let focus move up out of the guide
                    row < 0 -> {
                        false
                    }

                    row >= channels.size -> {
                        true
                    }

                    current.onChannel -> {
                        focus = current.copy(row = row, programStart = null)
                        true
                    }

                    else -> {
                        val rowPrograms = rowPrograms(row)
                        val target = rowPrograms.getOrNull(rowPrograms.indexAtTime(current.anchorHours))
                        focus = current.copy(row = row, programStart = target?.start)
                        true
                    }
                }
            }

            Key.DirectionLeft, Key.DirectionRight -> {
                val right = event.key == Key.DirectionRight
                val rowPrograms = rowPrograms(current.row)
                if (current.onChannel) {
                    // Left from the channel column leaves the guide
                    if (right && rowPrograms.isNotEmpty()) {
                        val target = rowPrograms[rowPrograms.indexAtTime(current.anchorHours)]
                        focus = current.copy(onChannel = false, programStart = target.start)
                    }
                    right
                } else if (focusedProgramIndex < 0) {
                    // The row's programs aren't loaded yet, so its channel is highlighted
                    if (!right) focus = current.copy(onChannel = true)
                    true
                } else {
                    val column = focusedColumn + if (right) 1 else -1
                    if (column < 0) {
                        focus = current.copy(onChannel = true)
                    } else if (column <= rowPrograms.lastIndex) {
                        val target = rowPrograms[column]
                        // Its start, or now if it's airing (it may have started before the guide)
                        val now = nowHours()
                        val anchor = if (now >= target.startHours && now < target.guideEndHours) now else target.startHours
                        focus = current.copy(programStart = target.start, anchorHours = anchor)
                    }
                    true
                }
            }

            else -> {
                false
            }
        }
    }

    Box(
        modifier =
            modifier
                .focusRequester(focusRequester)
                .onFocusChanged { guideFocused = it.isFocused }
                .onKeyEvent(::onKeyEvent)
                .focusable(),
    ) {
        ProgramGuide(
            state = state,
            dimensions = tvGuideDimensions,
            modifier = Modifier.fillMaxSize(),
        ) {
            guideStartHour = 0f
            currentTime(
                layoutInfo = {
                    ProgramGuideItem.CurrentTime(
                        hoursBetween(guideStart, LocalDateTime.now()),
                    )
                },
            ) {
                Surface(
                    colors =
                        SurfaceDefaults.colors(
                            MaterialTheme.colorScheme.tertiary.copy(
                                alpha = .25f,
                            ),
                        ),
                    modifier = Modifier,
                ) {
                    // Empty
                }
            }
            timeline(
                count = guideTimes.size,
                layoutInfo = { index ->
                    val start = guideTimes[index]
                    val end =
                        if (index < guideTimes.lastIndex) {
                            guideTimes[index + 1]
                        } else {
                            start.plusHours(1)
                        }
                    ProgramGuideItem.Timeline(
                        startHour = hoursBetween(guideStart, start),
                        endHour = hoursBetween(guideStart, end),
                    )
                },
            ) { index ->
                Box(
                    modifier =
                        Modifier
                            // Intentionally set background twice
                            // The second is padded so there are gaps between times
                            // The first covers those gaps
                            .background(MaterialTheme.colorScheme.background)
                            .padding(horizontal = 2.dp)
                            .fillMaxSize()
                            .background(
                                MaterialTheme.colorScheme.surfaceVariant,
                                shape = RoundedCornerShape(4.dp),
                            ),
                ) {
                    val guideTime = guideTimes[index]
                    val differentDay = guideTime.toLocalDate() != guideStart.toLocalDate()
                    val time =
                        DateUtils.formatDateTime(
                            context,
                            guideTime
                                .toInstant(OffsetDateTime.now().offset)
                                .epochSecond * 1000,
                            DateUtils.FORMAT_SHOW_TIME or if (differentDay) DateUtils.FORMAT_SHOW_WEEKDAY else 0,
                        )
                    Text(
                        text = time.toString(),
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.padding(2.dp),
                    )
                }
            }
            programs(
                count = programs.programs.size,
                layoutInfo = { programIndex ->
                    val program = programs.programs[programIndex]
                    val channelIndex = channels.indexOfFirst { it.id == program.channelId }
                    ProgramGuideItem.Program(
                        channelIndex,
                        program.startHours,
                        program.guideEndHours,
                    )
                },
            ) { programIndex ->
                val program = programs.programs[programIndex]
                val highlighted = guideFocused && programIndex == focusedProgramIndex
                Program(
                    guideStart = guideStart,
                    program = program,
                    colorCode = preferences.colorCodePrograms,
                    onClick = {
                        onClickProgram.invoke(programIndex, program)
                    },
                    onLongClick = {},
                    interactionSource = rememberHighlight(highlighted),
                    modifier =
                        Modifier
                            .focusProperties { canFocus = false }
                            .semantics { selected = highlighted },
                )
            }

            channels(
                count = channels.size,
                layoutInfo = { channelIndex ->
                    ProgramGuideItem.Channel(channelIndex)
                },
            ) { channelIndex ->
                val channel = channels[channelIndex]
                // Also while the focused row's programs aren't loaded yet
                val highlighted =
                    guideFocused && focus.row == channelIndex && (focus.onChannel || focusedProgramIndex < 0)
                Channel(
                    channel = channel,
                    channelIndex = channelIndex,
                    onClick = { onClickChannel.invoke(channelIndex, channel) },
                    onLongClick = {},
                    interactionSource = rememberHighlight(highlighted),
                    modifier =
                        Modifier
                            .focusProperties { canFocus = false }
                            .semantics { selected = highlighted },
                )
            }

            topCorner {
                Box(
                    Modifier
                        .fillMaxSize()
                        .background(MaterialTheme.colorScheme.surface),
                )
            }
        }
        if (refreshing) {
            CircularProgress(
                Modifier
                    .background(
                        MaterialTheme.colorScheme.background.copy(alpha = .5f),
                        shape = CircleShape,
                    ).size(64.dp)
                    .padding(16.dp)
                    .align(Alignment.BottomEnd),
            )
        }
    }
}

/**
 * Calls [onCheckTime] when the guide is shown, when the app comes back (eg the TV is turned on), and at each half hour
 * while the guide is on screen, so the guide keeps up with the current time
 */
@Composable
fun GuideTimeKeeper(
    onCheckTime: (appResumed: Boolean) -> Unit,
    now: () -> LocalDateTime = LocalDateTime::now,
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    val check by rememberUpdatedState(onCheckTime)
    LaunchedEffect(lifecycleOwner) {
        var shown = false
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            var appResumed = shown
            shown = true
            while (true) {
                check(appResumed)
                appResumed = false
                val time = now()
                // Just after the next half hour
                delay(Duration.between(time, time.roundDownToHalfHour().plusMinutes(30)).toMillis() + 1_000)
            }
        }
    }
}
