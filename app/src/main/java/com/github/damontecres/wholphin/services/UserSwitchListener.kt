package com.github.damontecres.wholphin.services

import android.content.Context
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import androidx.lifecycle.lifecycleScope
import com.github.damontecres.wholphin.BuildConfig
import com.github.damontecres.wholphin.data.SeerrServerDao
import com.github.damontecres.wholphin.data.ServerRepository
import com.github.damontecres.wholphin.data.model.JellyfinUser
import com.github.damontecres.wholphin.data.model.SeerrAuthMethod
import com.github.damontecres.wholphin.ui.launchDefault
import com.github.damontecres.wholphin.ui.launchIO
import com.github.damontecres.wholphin.util.WholphinDispatchers
import dagger.hilt.android.qualifiers.ActivityContext
import dagger.hilt.android.scopes.ActivityScoped
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import timber.log.Timber
import javax.inject.Inject
import kotlin.coroutines.cancellation.CancellationException

/**
 * Listens for JF user switching in the app to also switch other settings like Seerr user/server
 */
@ActivityScoped
class UserSwitchListener
    @Inject
    constructor(
        @param:ActivityContext private val context: Context,
        private val serverRepository: ServerRepository,
        private val seerrServerRepository: SeerrServerRepository,
        private val seerrServerDao: SeerrServerDao,
        private val seerrApi: SeerrApi,
        private val homeSettingsService: HomeSettingsService,
        private val serverPluginApi: ServerPluginApi,
    ) {
        init {
            context as AppCompatActivity
            context.lifecycleScope.launchDefault {
                serverRepository.currentUserFlow
                    .distinctUntilChanged { old, new ->
                        old?.id == new?.id && old?.uiLanguage == new?.uiLanguage
                    }.collectLatest { user ->
                        Timber.d("UserSwitch: %s", user?.id)
                        seerrServerRepository.clear()
                        homeSettingsService.currentSettings.update { HomePageResolvedSettings.EMPTY }
                        if (user != null) {
                            switchUser(user)
                        }
                    }
            }
        }

        private suspend fun switchUser(user: JellyfinUser) =
            supervisorScope {
                // Switch the locale to either the user's choice or the system default (empty)
                val localeList =
                    user.uiLanguage?.let { LocaleListCompat.forLanguageTags(it) }
                        ?: LocaleListCompat.getEmptyLocaleList()
                Timber.i("Switching locale to %s", localeList)
                withContext(WholphinDispatchers.Main) {
                    AppCompatDelegate.setApplicationLocales(localeList)
                }

                // Check if plugin is installed, then for home settings & seerr settings
                launchIO {
                    val serverPluginInstalled =
                        try {
                            serverPluginApi.checkInstalled()
                        } catch (ex: CancellationException) {
                            throw ex
                        } catch (ex: Exception) {
                            Timber.e(ex, "Error checking for server plugin")
                            false
                        }
                    Timber.i("Server plugin installed: %s", serverPluginInstalled)
                    serverRepository.serverPluginInstalled.value = serverPluginInstalled

                    launchIO {
                        // Check for home settings
                        homeSettingsService.loadCurrentSettings(user)
                    }

                    if (BuildConfig.DISCOVER_ENABLED) {
                        // Check for seerr server
                        launchIO {
                            if (serverPluginInstalled) {
                                serverPluginApi.fetchSeerrSettings()?.let {
                                    Timber.d("Trying seerr auto login")
                                    val result = seerrServerRepository.usePluginProvidedServer(it)
                                    if (result) {
                                        // Successfully used server plugin provided seerr
                                        Timber.i("Seerr auto login succeeded")
                                        return@launchIO
                                    }
                                }
                            }
                            Timber.v("Checking for existing configured seerr server")
                            // Either no server plugin seerr or there was an issue with it
                            seerrServerDao
                                .getUsersByJellyfinUser(user.rowId)
                                .lastOrNull()
                                ?.let { seerrUser ->
                                    val server =
                                        seerrServerDao.getServer(seerrUser.serverId)?.server
                                    if (server != null) {
                                        Timber.i("Found a seerr user & server")
                                        try {
                                            seerrApi.update(server.url, seerrUser.credential?.decrypted)
                                            val userConfig =
                                                if (seerrUser.authMethod != SeerrAuthMethod.API_KEY) {
                                                    seerrServerRepository.seerrLogin(
                                                        seerrApi.api,
                                                        seerrUser.authMethod,
                                                        seerrUser.username,
                                                        seerrUser.password?.decrypted,
                                                    )
                                                } else {
                                                    seerrApi.api.usersApi.authMeGet()
                                                }
                                            seerrServerRepository.set(
                                                server,
                                                seerrUser,
                                                userConfig,
                                            )
                                        } catch (ex: Exception) {
                                            Timber.w(
                                                ex,
                                                "Error logging into %s",
                                                server.url,
                                            )
                                            seerrServerRepository.error(server, seerrUser, ex)
                                        }
                                    }
                                }
                        }
                    }
                }
            }
    }
