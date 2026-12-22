package com.github.damontecres.wholphin.services.streamahead

import com.github.damontecres.wholphin.BuildConfig
import com.github.damontecres.wholphin.services.hilt.AuthOkHttpClient
import com.github.damontecres.wholphin.util.WholphinDispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Client for StreamAhead. See FORK.md for the API it expects.
 *
 * Requests carry the current user's Jellyfin token, which StreamAhead must check with Jellyfin.
 */
@Singleton
class StreamAheadService
    @Inject
    constructor(
        @param:AuthOkHttpClient private val okHttpClient: OkHttpClient,
    ) {
        private val json = Json { ignoreUnknownKeys = true }
        private val baseUrl = BuildConfig.STREAMAHEAD_URL.trim().toHttpUrlOrNull()

        /**
         * Whether this build was given a StreamAhead address
         */
        val enabled: Boolean get() = baseUrl != null

        /**
         * Fetch a series starting at the given episode
         *
         * @throws StreamAheadException if StreamAhead cannot be reached or refuses the request
         */
        suspend fun startSeries(
            tmdbId: Int,
            season: Int,
            episode: Int,
        ) = withContext(WholphinDispatchers.IO) {
            val url =
                baseUrl
                    ?.newBuilder()
                    ?.addPathSegments("api/v1/series/$tmdbId/start")
                    ?.build()
                    ?: throw StreamAheadException("StreamAhead is not configured")
            val body =
                json
                    .encodeToString(StartSeriesRequest.serializer(), StartSeriesRequest(season, episode))
                    .toRequestBody("application/json".toMediaType())
            val request =
                Request
                    .Builder()
                    .url(url)
                    .post(body)
                    .build()
            try {
                okHttpClient.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        val message = parseError(response.body.string())
                        throw StreamAheadException(message ?: "StreamAhead returned HTTP ${response.code}")
                    }
                }
            } catch (ex: IOException) {
                throw StreamAheadException("Could not reach StreamAhead", ex)
            }
        }

        private fun parseError(body: String): String? =
            try {
                json.decodeFromString(StreamAheadError.serializer(), body).message
            } catch (_: SerializationException) {
                null
            } catch (_: IllegalArgumentException) {
                null
            }
    }

class StreamAheadException(
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)

@Serializable
data class StartSeriesRequest(
    val season: Int,
    val episode: Int,
)

@Serializable
data class StreamAheadError(
    val message: String? = null,
)
