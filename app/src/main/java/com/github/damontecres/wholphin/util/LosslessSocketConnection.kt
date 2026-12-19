package com.github.damontecres.wholphin.util

import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import okhttp3.OkHttp
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.jellyfin.sdk.api.client.util.AuthorizationHeaderBuilder
import org.jellyfin.sdk.api.sockets.SocketConnection
import org.jellyfin.sdk.api.sockets.SocketConnectionState
import timber.log.Timber

/**
 * A [StateFlow] that, unlike [kotlinx.coroutines.flow.MutableStateFlow], does not conflate
 * values.
 *
 * A [kotlinx.coroutines.flow.MutableStateFlow] only ever holds the latest value: a value set
 * before a collector has consumed the previous one is silently dropped. That is the right
 * behavior for a state, but for a stream of received WebSocket messages it means every message
 * in a burst is lost except the last one.
 *
 * This implementation keeps every emitted value until the collectors have consumed it: it is a
 * [kotlinx.coroutines.flow.SharedFlow] with a replay of one, so a new collector observes the
 * current value just like with a [StateFlow], and a large extra buffer, so bursts are queued for
 * slow collectors instead of being conflated.
 */
class LosslessStateFlow<T>(private val initialValue: T) : StateFlow<T> {
    private companion object {
        const val BUFFER_SIZE = 1_000
    }

    private val flow = MutableSharedFlow<T>(replay = 1, extraBufferCapacity = BUFFER_SIZE)

    init {
        flow.tryEmit(initialValue)
    }

    override val value: T
        get() = flow.replayCache.lastOrNull() ?: initialValue

    override val replayCache: List<T>
        get() = flow.replayCache

    override suspend fun collect(collector: FlowCollector<T>): Nothing {
        flow.collect(collector)
        error("Shared flow should never complete")
    }

    /**
     * Non-suspending emit for callers that are not in a coroutine, such as OkHttp's WebSocket
     * callbacks. Values are queued in order and delivered to every collector.
     *
     * @return false when the buffer is full and the value was dropped
     */
    fun tryEmitValue(value: T): Boolean = flow.tryEmit(value)
}

/**
 * WebSocket connection for the Jellyfin SDK that, unlike the SDK's `OkHttpSocketConnection`,
 * delivers every incoming message.
 *
 * The SDK's connection exposes the received messages through a plain
 * [kotlinx.coroutines.flow.MutableStateFlow], which only holds the latest value. When the server
 * sends several messages back to back — as it does for a SyncPlay command and the group state
 * update it always follows — the messages arrive in a single burst and all but the last one are
 * dropped before a collector can observe them. The dropped messages are the SyncPlay commands,
 * which leaves this client out of sync with the group.
 *
 * This connection is a copy of the SDK's with the message delivery routed through a
 * [LosslessStateFlow] instead, so bursts are buffered and delivered in order.
 */
class LosslessSocketConnection(
    private val client: OkHttpClient,
) : SocketConnection {
    private companion object {
        const val CLOSE_REASON_NORMAL = 1000
    }

    private var webSocket: WebSocket? = null

    private val _state = LosslessStateFlow<SocketConnectionState>(SocketConnectionState.Disconnected())
    override val state: StateFlow<SocketConnectionState> = _state

    private val listener = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            Timber.d("WebSocket has opened")
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            Timber.d("Receiving (raw) message $text")

            // Runs on OkHttp's socket thread. Emitted non-suspending so the messages are queued
            // in the order they arrive, without waiting on a collector
            if (!_state.tryEmitValue(SocketConnectionState.Message(text))) {
                Timber.w("Dropped socket message: lossless buffer is full")
            }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            Timber.d("WebSocket is closing, code=$code, reason=$reason")
        }

        @Suppress("PARAMETER_NAME_CHANGED_ON_OVERRIDE")
        override fun onClosed(closedWebSocket: WebSocket, code: Int, reason: String) {
            Timber.d("WebSocket has closed, code=$code, reason=$reason")
            _state.tryEmitValue(SocketConnectionState.Disconnected())

            if (webSocket == closedWebSocket) webSocket = null
        }

        @Suppress("PARAMETER_NAME_CHANGED_ON_OVERRIDE")
        override fun onFailure(failedWebSocket: WebSocket, t: Throwable, response: Response?) {
            Timber.w(t, "WebSocket has failed")
            _state.tryEmitValue(SocketConnectionState.Disconnected(t))

            if (webSocket == failedWebSocket) webSocket = null
        }
    }

    override suspend fun connect(
        url: String,
        clientName: String,
        clientVersion: String,
        deviceId: String,
        deviceName: String,
        accessToken: String,
        languages: List<String>,
    ): Boolean {
        if (webSocket != null) disconnect()

        val request =
            Request.Builder().apply {
                this.url(url)
                val authorization =
                    AuthorizationHeaderBuilder.buildHeader(
                        clientName = clientName,
                        clientVersion = clientVersion,
                        deviceId = deviceId,
                        deviceName = deviceName,
                        accessToken = accessToken,
                    )
                header("Authorization", authorization)
                header("User-Agent", "${clientName}/${clientVersion} via jellyfin-sdk-kotlin (OkHttp/${OkHttp.VERSION})")
                if (languages.isNotEmpty()) header("Accept-Language", languages.joinToString(","))
            }.build()

        _state.tryEmitValue(SocketConnectionState.Connecting)
        Timber.i("Connecting to $url")
        webSocket = client.newWebSocket(request, listener)

        // Wait until the first non-connect message and check if it is not disconnected
        // to ensure we have a valid connection
        return state.first { it != SocketConnectionState.Connecting } !is SocketConnectionState.Disconnected
    }

    override suspend fun send(message: String): Boolean {
        Timber.d("Sending (raw) message $message")

        val ws = webSocket

        // No existing socket
        if (ws == null) {
            Timber.w("Unable to send message: webSocket is null")
            return false
        }

        val sent = ws.send(message)
        if (!sent) Timber.w("Unable to send message: OkHttp returned false")

        return sent
    }

    override suspend fun disconnect() {
        if (webSocket != null) {
            Timber.i("Disconnecting")
            webSocket?.close(CLOSE_REASON_NORMAL, null)
            webSocket = null
        }
    }
}
