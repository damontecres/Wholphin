package com.github.damontecres.wholphin.ui.preferences

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.graphics.drawable.toBitmap
import androidx.core.net.toUri
import androidx.datastore.core.DataStore
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.github.damontecres.wholphin.R
import com.github.damontecres.wholphin.WholphinApplication
import com.github.damontecres.wholphin.data.ServerRepository
import com.github.damontecres.wholphin.data.model.JellyfinUser
import com.github.damontecres.wholphin.preferences.AppPreferences
import com.github.damontecres.wholphin.preferences.resetSubtitles
import com.github.damontecres.wholphin.preferences.updateSubtitlePreferences
import com.github.damontecres.wholphin.services.BackdropService
import com.github.damontecres.wholphin.services.DeviceProfileService
import com.github.damontecres.wholphin.services.NavigationManager
import com.github.damontecres.wholphin.services.Release
import com.github.damontecres.wholphin.services.ScreensaverService
import com.github.damontecres.wholphin.services.SeerrServerRepository
import com.github.damontecres.wholphin.services.ServerReportService
import com.github.damontecres.wholphin.services.TrailerService
import com.github.damontecres.wholphin.services.UpdateChecker
import com.github.damontecres.wholphin.ui.launchIO
import com.github.damontecres.wholphin.ui.setup.ServerVersionSupported
import com.github.damontecres.wholphin.util.DataLoadingState
import com.github.damontecres.wholphin.util.ExceptionHandler
import com.github.damontecres.wholphin.util.LoadingState
import com.github.damontecres.wholphin.util.profile.AvcLevel
import com.github.damontecres.wholphin.util.profile.HevcLevel
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import org.jellyfin.sdk.api.client.ApiClient
import timber.log.Timber
import javax.inject.Inject

@HiltViewModel
class PreferencesViewModel
    @Inject
    constructor(
        @param:ApplicationContext private val context: Context,
        private val api: ApiClient,
        val preferenceDataStore: DataStore<AppPreferences>,
        val navigationManager: NavigationManager,
        val backdropService: BackdropService,
        val screensaverService: ScreensaverService,
        private val serverRepository: ServerRepository,
        private val seerrServerRepository: SeerrServerRepository,
        private val updateChecker: UpdateChecker,
        private val serverReportService: ServerReportService,
        private val deviceProfileService: DeviceProfileService,
    ) : ViewModel() {
        val currentUser =
            serverRepository.currentUserFlow.stateIn(
                viewModelScope,
                SharingStarted.Eagerly,
                null,
            )
        val currentUserDto =
            serverRepository.currentUserDtoFlow.stateIn(
                viewModelScope,
                SharingStarted.Eagerly,
                null,
            )

        val seerrConnection = seerrServerRepository.connection

        val detectedAvcLevel =
            deviceProfileService.mediaCodecCapabilitiesTest.getAVCMainLevel().let { level ->
                AvcLevel.entries.firstOrNull { it.level == level } ?: AvcLevel.entries.first()
            }

        val detectedHevcLevel =
            deviceProfileService.mediaCodecCapabilitiesTest.getHevcMainLevel().let { level ->
                HevcLevel.entries.firstOrNull { it.level == level } ?: HevcLevel.entries.first()
            }

        private val _quickConnectStatus = MutableStateFlow<LoadingState>(LoadingState.Pending)
        val quickConnectStatus: StateFlow<LoadingState> = _quickConnectStatus

        val releaseNotes = MutableStateFlow<DataLoadingState<Release>>(DataLoadingState.Pending)

        val externalPlayers = MutableStateFlow<List<ExternalPlayerApp>>(emptyList())

        val trailerApps = MutableStateFlow<List<ExternalPlayerApp>>(emptyList())

        val serverSupported =
            serverRepository.currentServerFlow
                .map {
                    val serverVersion = it?.serverVersion
                    serverVersion to
                        when {
                            serverVersion == null -> ServerVersionSupported.NOT_SUPPORTED
                            serverVersion < WholphinApplication.minimumServerVersion -> ServerVersionSupported.NOT_SUPPORTED
                            serverVersion < WholphinApplication.newMinimumServerVersion -> ServerVersionSupported.NOT_SUPPORTED_IN_FUTURE
                            else -> ServerVersionSupported.SUPPORTED
                        }
                }.stateIn(
                    viewModelScope,
                    SharingStarted.Eagerly,
                    null to ServerVersionSupported.SUPPORTED,
                )

        init {
            viewModelScope.launchIO {
                val fakeIntent =
                    Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType("https://damontecres.com/video.mp4".toUri(), "video/*")
                    }
                val externalPlayers = getExternalPlayers(context)
                val systemDefault =
                    ExternalPlayerApp(
                        name = context.getString(R.string.system_default),
                        icon = null,
                        identifier = "",
                    )
                this@PreferencesViewModel.externalPlayers.update { listOf(systemDefault) + externalPlayers }
                this@PreferencesViewModel.trailerApps.update { listOf(systemDefault) + getYoutubeTrailerApps(context) }
            }
        }

        fun sendAppLogs() {
            viewModelScope.launchIO { serverReportService.sendAppLogs() }
        }

        fun resetSubtitleSettings() {
            viewModelScope.launchIO {
                resetSubtitleSettings(preferenceDataStore)
            }
        }

        fun setPin(
            user: JellyfinUser,
            pin: String?,
        ) {
            viewModelScope.launchIO(ExceptionHandler(autoToast = true)) {
                serverRepository.updateUserAuth(user, pin, false)
            }
        }

        fun setRequireLogin(user: JellyfinUser) {
            viewModelScope.launchIO(ExceptionHandler(autoToast = true)) {
                serverRepository.updateUserAuth(user, null, true)
            }
        }

        fun removeLoginAndPin(user: JellyfinUser) {
            viewModelScope.launchIO(ExceptionHandler(autoToast = true)) {
                serverRepository.updateUserAuth(user, null, false)
            }
        }

        fun resetQuickConnectStatus() {
            _quickConnectStatus.value = LoadingState.Pending
        }

        fun authorizeQuickConnect(code: String) {
            viewModelScope.launchIO {
                _quickConnectStatus.value = LoadingState.Loading
                try {
                    val success = serverRepository.authorizeQuickConnect(code)
                    _quickConnectStatus.value =
                        if (success) {
                            LoadingState.Success
                        } else {
                            LoadingState.Error("Authorization failed")
                        }
                } catch (e: Exception) {
                    _quickConnectStatus.value = LoadingState.Error(e)
                }
            }
        }

        fun fetchReleaseNotes() {
            viewModelScope.launchIO {
                releaseNotes.update { DataLoadingState.Loading }
                try {
                    val release = updateChecker.getRelease(updateChecker.getInstalledVersion())
                    if (release != null) {
                        releaseNotes.update { DataLoadingState.Success(release) }
                    } else {
                        releaseNotes.update { DataLoadingState.Error("Release not found") }
                    }
                } catch (ex: Exception) {
                    Timber.e(ex, "Error fetching release")
                    releaseNotes.update { DataLoadingState.Error(ex) }
                }
            }
        }

        companion object {
            suspend fun resetSubtitleSettings(appPreferences: DataStore<AppPreferences>) {
                appPreferences.updateData {
                    it.updateSubtitlePreferences {
                        resetSubtitles()
                    }
                }
            }
        }
    }

data class ExternalPlayerApp(
    val name: String,
    val icon: ImageBitmap?,
    val identifier: String,
)

fun getExternalPlayers(context: Context): List<ExternalPlayerApp> {
    val fakeIntent =
        Intent(Intent.ACTION_VIEW).apply {
            setDataAndType("https://damontecres.com/video.mp4".toUri(), "video/*")
        }
    return queryApps(context, fakeIntent)
}

/**
 * Lists the apps that handle `vnd.youtube` links, which includes third party clients such as SmartTube
 *
 * @see TrailerService.createYouTubeIntent
 */
fun getYoutubeTrailerApps(context: Context): List<ExternalPlayerApp> {
    val fakeIntent = TrailerService.createYouTubeIntent("00000000000")
    return queryApps(context, fakeIntent)
}

private fun queryApps(
    context: Context,
    intent: Intent,
): List<ExternalPlayerApp> =
    context.packageManager
        .queryIntentActivities(intent, PackageManager.MATCH_ALL)
        .filter { it.priority >= 0 }
        .map {
            val component =
                ComponentName(
                    it.activityInfo.packageName,
                    it.activityInfo.name,
                )
            ExternalPlayerApp(
                name = it.loadLabel(context.packageManager).toString(),
                icon =
                    it
                        .loadIcon(context.packageManager)
                        .toBitmap()
                        .asImageBitmap(),
                identifier = component.flattenToString(),
            )
        }
