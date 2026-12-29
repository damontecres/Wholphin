package com.github.damontecres.wholphin.services

import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.core.net.toUri
import com.github.damontecres.wholphin.R
import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.data.model.LocalTrailer
import com.github.damontecres.wholphin.data.model.RemoteTrailer
import com.github.damontecres.wholphin.data.model.Trailer
import com.github.damontecres.wholphin.ui.isNotNullOrBlank
import com.github.damontecres.wholphin.ui.nav.Destination
import com.github.damontecres.wholphin.ui.preferences.getYoutubeTrailerApps
import dagger.hilt.android.qualifiers.ApplicationContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.extensions.libraryApi
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Gets trailers for media
 */
@Singleton
class TrailerService
    @Inject
    constructor(
        @param:ApplicationContext private val context: Context,
        private val api: ApiClient,
    ) {
        fun getRemoteTrailers(item: BaseItem): List<Trailer> =
            item.data.remoteTrailers
                ?.mapNotNull { t ->
                    t.url?.let { url ->
                        val name =
                            t.name
                                // TODO would be nice to clean up the trailer name
//                                                ?.replace(item.name ?: "", "")
//                                                ?.removePrefix(" - ")
                                ?: context.resources.getQuantityString(R.plurals.trailers, 1)
                        val subtitle =
                            when (url.toUri().host) {
                                "youtube.com", "www.youtube.com", "youtu.be" -> "YouTube"
                                else -> null
                            }
                        RemoteTrailer(name, url, subtitle)
                    }
                }.orEmpty()
                .sortedWith(
                    compareBy(
                        {
                            // Try to show official trailers first & teasers last
                            when {
                                it.name.contains("Official Trailer", true) -> 0
                                it.name.contains("Official Theatrical Trailer", true) -> 0
                                it.name.contains("Teaser", true) -> 10
                                it.name.contains("Trailer", true) -> 1
                                else -> 5
                            }
                        },
                        {
                            it.name
                        },
                    ),
                )

        suspend fun getLocalTrailers(item: BaseItem): List<Trailer> {
            val localTrailerCount = item.data.localTrailerCount ?: return emptyList()
            val localTrailers =
                if (localTrailerCount > 0) {
                    api.libraryApi.getLocalTrailers(item.id).content.map {
                        LocalTrailer(BaseItem.from(it, api))
                    }
                } else {
                    listOf()
                }
            return localTrailers
        }

        companion object {
            /**
             * Note: This is explicitly <b>not</b> a member function because the injected Context is not an Activity.
             * We want to start the intent without a new task which requires the Activity context
             *
             * This can be provided by LocalContext.current from Compose
             */
            fun onClick(
                context: Context,
                trailer: Trailer,
                navigateTo: (Destination) -> Unit,
                trailerApp: String? = null,
            ) {
                when (trailer) {
                    is LocalTrailer -> {
                        navigateTo.invoke(
                            Destination.Playback(
                                itemId = trailer.baseItem.id,
                                positionMs = 0L,
                            ),
                        )
                    }

                    is RemoteTrailer -> {
                        val intents =
                            buildList {
                                extractYouTubeVideoId(trailer.url)?.let { videoId ->
                                    // Try the chosen app first, then whichever app Android picks for YouTube links
                                    trailerApp
                                        ?.let { appId ->
                                            // Make sure player is available, user could have uninstalled it
                                            if (getYoutubeTrailerApps(context).firstOrNull { it.identifier == appId } != null) {
                                                createYouTubeIntent(videoId)
                                                    .setComponent(ComponentName.unflattenFromString(appId))
                                                    .let(::add)
                                            }
                                        }
                                }
                                add(Intent(Intent.ACTION_VIEW, trailer.url.toUri()))
                            }
                        val started =
                            intents.any {
                                try {
                                    context.startActivity(it)
                                    true
                                } catch (ex: ActivityNotFoundException) {
                                    Timber.w(ex, "Could not start %s", it)
                                    false
                                }
                            }
                        if (!started) {
                            Toast
                                .makeText(context, R.string.no_trailer_app, Toast.LENGTH_LONG)
                                .show()
                        }
                    }
                }
            }

            /**
             * Extracts the video ID from a YouTube watch or youtu.be URL, returning null for any other URL
             */
            fun extractYouTubeVideoId(url: String): String? {
                val httpUrl = url.toHttpUrlOrNull() ?: return null
                val domain = httpUrl.let { it.topPrivateDomain() ?: it.host }
                return when (domain) {
                    "youtube.com" -> httpUrl.queryParameter("v")
                    "youtu.be" -> httpUrl.pathSegments.firstOrNull()
                    else -> null
                }.takeIf { it.isNotNullOrBlank() }
            }

            /**
             * Creates an intent to opens video in any YouTube client, such as YouTube or SmartTube
             *
             * Android 12+ offers a web link only to browsers and apps with approved domains, which hides SmartTube
             * from the chooser: the `vnd.youtube` scheme skips that approval, so every client that registers it appears
             */
            fun createYouTubeIntent(videoId: String) = Intent(Intent.ACTION_VIEW, "vnd.youtube://$videoId".toUri())
        }
    }
