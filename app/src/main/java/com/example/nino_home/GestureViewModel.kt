package com.example.nino_home

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.nino_home.audio.PlayWavFeed
import com.example.nino_home.audio.StreamingPcmDecoder
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

data class GestureUiState(
    val actions: List<String> = emptyList(),
    val audioByAction: Map<String, String> = emptyMap(),
    val loadingActions: Boolean = false,
    val playing: String? = null,
    val holdingWalk: Boolean = false,
    val busy: Boolean = false,
    val statusMessage: String? = null,
    val error: String? = null,
    val batteryLabel: String? = null,
    val batteryLoading: Boolean = false,
)

class GestureViewModel(application: Application) : AndroidViewModel(application) {
    private val _uiState = MutableStateFlow(GestureUiState())
    val uiState: StateFlow<GestureUiState> = _uiState

    private val session = AtomicInteger(0)
    private val ownsGesture = AtomicBoolean(false)
    private val ownsClip = AtomicBoolean(false)
    private val actionGate = Mutex()
    private var holdJob: Job? = null
    private var clipJob: Job? = null
    private var lastHost: String? = null

    fun loadActions(host: String?) {
        val robotHost = host?.trim().orEmpty()
        if (robotHost.isEmpty()) {
            _uiState.value = _uiState.value.copy(
                actions = emptyList(),
                loadingActions = false,
                error = "Select a device on the same Wi-Fi first.",
            )
            return
        }
        lastHost = robotHost
        viewModelScope.launch(Dispatchers.IO) {
            _uiState.value = _uiState.value.copy(
                loadingActions = true,
                error = null,
                statusMessage = if (_uiState.value.playing == null) null else _uiState.value.statusMessage,
            )
            runCatching { getCatalog(robotHost) }
                .onSuccess { catalog ->
                    if (!catalog.ok) {
                        _uiState.value = _uiState.value.copy(
                            loadingActions = false,
                            actions = emptyList(),
                            audioByAction = emptyMap(),
                            error = gestureRefusalMessage(catalog.error, null),
                        )
                    } else {
                        _uiState.value = _uiState.value.copy(
                            loadingActions = false,
                            actions = catalog.actions,
                            audioByAction = catalog.audioByAction,
                            error = null,
                        )
                    }
                }
                .onFailure { error ->
                    _uiState.value = _uiState.value.copy(
                        loadingActions = false,
                        error = error.message ?: "Could not load gestures.",
                    )
                }
        }
    }

    fun play(host: String?, name: String) {
        val robotHost = host?.trim().orEmpty()
        if (robotHost.isEmpty()) {
            _uiState.value = _uiState.value.copy(error = "Select a device on the same Wi-Fi first.")
            return
        }
        lastHost = robotHost
        val id = session.incrementAndGet()
        holdJob?.cancel()
        holdJob = null
        viewModelScope.launch(Dispatchers.IO) {
            _uiState.value = _uiState.value.copy(busy = true, holdingWalk = false, error = null)
            val result = runCatching {
                actionGate.withLock {
                    if (session.get() != id) return@withLock null
                    stopOwned(robotHost)
                    if (session.get() != id) return@withLock null
                    val audioTag = _uiState.value.audioByAction[name]?.takeIf { it.isNotBlank() }
                    if (audioTag != null) {
                        if (session.get() != id) return@withLock null
                        queueGestureClip(robotHost, audioTag)
                        ownsClip.set(true)
                        if (session.get() != id) {
                            cancelGestureClip()
                            runCatching { postPlayWavStop(robotHost) }
                            ownsClip.set(false)
                            return@withLock null
                        }
                    }
                    val reply = postAction(robotHost, name)
                    if (reply.ok && session.get() == id) {
                        ownsGesture.set(true)
                    } else if (ownsClip.getAndSet(false)) {
                        cancelGestureClip()
                        runCatching { postPlayWavStop(robotHost) }
                        if (reply.ok) runCatching { postActionsStop(robotHost) }
                    } else if (reply.ok) {
                        runCatching { postAction(robotHost, "stop") }
                    }
                    reply
                }
            }
            if (session.get() != id) return@launch
            val reply = result.getOrElse { error ->
                ownsGesture.set(false)
                if (ownsClip.getAndSet(false)) {
                    cancelGestureClip()
                    runCatching { postPlayWavStop(robotHost) }
                }
                _uiState.value = _uiState.value.copy(
                    busy = false,
                    playing = null,
                    holdingWalk = false,
                    error = error.message ?: "Could not start the gesture.",
                )
                return@launch
            }
            if (reply == null) return@launch
            if (!reply.ok) {
                ownsGesture.set(false)
                _uiState.value = _uiState.value.copy(
                    busy = false,
                    playing = null,
                    holdingWalk = false,
                    error = gestureRefusalMessage(reply.error, reply.detail),
                )
                return@launch
            }
            val walking = name == WALK_FRONT_ACTION
            _uiState.value = _uiState.value.copy(
                busy = false,
                playing = name,
                holdingWalk = walking,
                statusMessage = if (walking) "Walking. Tap Stop to end it." else "Playing $name",
                error = null,
            )
            if (walking && session.get() == id) {
                holdJob = launch { holdWalk(robotHost, id) }
            }
        }
    }

    fun stop(host: String? = lastHost) {
        val robotHost = host?.trim().orEmpty().ifEmpty { return }
        val id = session.incrementAndGet()
        holdJob?.cancel()
        holdJob = null
        viewModelScope.launch(Dispatchers.IO) {
            _uiState.value = _uiState.value.copy(busy = true, holdingWalk = false, error = null)
            val result = runCatching {
                actionGate.withLock {
                    if (session.get() != id) return@withLock null
                    if (ownsClip.get()) {
                        stopPaired(robotHost)
                        GestureActionReply(ok = true)
                    } else {
                        ownsGesture.set(false)
                        postAction(robotHost, "stop")
                    }
                }
            }
            if (session.get() != id) return@launch
            result.onFailure { error ->
                _uiState.value = _uiState.value.copy(
                    busy = false,
                    playing = null,
                    holdingWalk = false,
                    error = error.message ?: "Could not stop the gesture.",
                )
            }.onSuccess { reply ->
                if (reply == null) return@onSuccess
                val message = if (reply.ok) "Stopped" else gestureRefusalMessage(reply.error, reply.detail)
                _uiState.value = _uiState.value.copy(
                    busy = false,
                    playing = null,
                    holdingWalk = false,
                    statusMessage = message,
                    error = if (reply.ok) null else message,
                )
            }
        }
    }

    /** Stop a gesture this app started when the Actions page closes. */
    fun release() {
        val robotHost = lastHost ?: return
        val wasPlaying = _uiState.value.playing != null || _uiState.value.holdingWalk || ownsGesture.get()
        val id = session.incrementAndGet()
        holdJob?.cancel()
        holdJob = null
        _uiState.value = _uiState.value.copy(
            playing = null,
            holdingWalk = false,
            busy = false,
            statusMessage = if (wasPlaying) "Stopped" else _uiState.value.statusMessage,
        )
        if (!wasPlaying) return
        Thread {
            runBlocking {
                runCatching {
                    actionGate.withLock {
                        if (session.get() != id) return@withLock
                        stopOwned(robotHost)
                    }
                }
            }
        }.start()
    }

    fun refreshBattery(host: String?) {
        val robotHost = host?.trim().orEmpty()
        if (robotHost.isEmpty()) {
            _uiState.value = _uiState.value.copy(error = "Select a device on the same Wi-Fi first.")
            return
        }
        lastHost = robotHost
        viewModelScope.launch(Dispatchers.IO) {
            _uiState.value = _uiState.value.copy(batteryLoading = true)
            runCatching { getBattery(robotHost) }
                .onSuccess { status ->
                    _uiState.value = _uiState.value.copy(
                        batteryLoading = false,
                        batteryLabel = status.levelLabel,
                    )
                }
                .onFailure { error ->
                    _uiState.value = _uiState.value.copy(
                        batteryLoading = false,
                        error = error.message ?: "Could not read the battery.",
                    )
                }
        }
    }

    private suspend fun holdWalk(host: String, id: Int) {
        while (currentCoroutineContext().isActive && session.get() == id) {
            val reply = runCatching { postActionLocked(host, "hold") }
            if (session.get() != id || !currentCoroutineContext().isActive) return
            val hold = reply.getOrElse { error ->
                ownsGesture.set(false)
                runCatching { postActionLocked(host, "stop") }
                _uiState.value = _uiState.value.copy(
                    playing = null,
                    holdingWalk = false,
                    error = error.message ?: "Walk hold failed.",
                )
                return
            }
            if (!hold.ok) {
                ownsGesture.set(false)
                runCatching { postActionLocked(host, "stop") }
                _uiState.value = _uiState.value.copy(
                    playing = null,
                    holdingWalk = false,
                    error = gestureRefusalMessage(hold.error, hold.detail),
                )
                return
            }
            delay(HOLD_INTERVAL_MS)
        }
    }

    override fun onCleared() {
        release()
        super.onCleared()
    }

    private suspend fun postActionLocked(host: String, action: String): GestureActionReply {
        return actionGate.withLock { postAction(host, action) }
    }

    private fun getCatalog(host: String): GestureCatalog {
        val body = httpGet("http://$host:$ROBOT_HTTP_PORT/actions")
        return parseGestureCatalog(body)
    }

    private fun getBattery(host: String): BatteryStatus {
        val body = httpGet("http://$host:$ROBOT_HTTP_PORT/battery")
        return parseBatteryStatus(body)
    }

    private fun postAction(host: String, name: String): GestureActionReply {
        val body = JSONObject().put("name", name)
        val text = httpPost("http://$host:$ROBOT_HTTP_PORT/actions/play", body)
        return parseGestureActionReply(text)
    }

    /** Drop a clip this screen queued, and end a paired pose sequence if one is still running. */
    private fun stopOwned(host: String) {
        if (ownsClip.get()) {
            stopPaired(host)
        } else if (ownsGesture.getAndSet(false)) {
            runCatching { postAction(host, "stop") }
        }
    }

    private fun stopPaired(host: String) {
        ownsClip.set(false)
        ownsGesture.set(false)
        cancelGestureClip()
        val poses = runCatching { postActionsStop(host) }
        val clip = runCatching { postPlayWavStop(host) }
        poses.getOrThrow()
        clip.getOrThrow()
    }

    /**
     * The robot rejects a body over 384 KiB. Convert the clip to 16 kHz mono,
     * queue the first slice, and keep sending the rest while the poses run.
     */
    private suspend fun queueGestureClip(host: String, tag: String) {
        cancelGestureClip()
        val uri = stageGestureWav(tag)
        val ready = CompletableDeferred<Unit>()
        val bot = BotService(
            serviceName = host,
            serviceType = "",
            host = host,
            hostName = null,
            port = ROBOT_HTTP_PORT,
        )
        val job = viewModelScope.launch(Dispatchers.IO) {
            try {
                StreamingPcmDecoder(getApplication(), uri).use { decoder ->
                    PlayWavFeed.streamLive(
                        bot = bot,
                        decoder = decoder,
                        onChunkQueued = { count ->
                            if (count >= 1) ready.complete(Unit)
                        },
                    )
                }
                if (!ready.isCompleted) {
                    ready.completeExceptionally(IOException("Clip was empty."))
                }
            } catch (error: Exception) {
                if (!ready.isCompleted) ready.completeExceptionally(error)
            }
        }
        clipJob = job
        try {
            ready.await()
        } catch (error: Exception) {
            job.cancel()
            PlayWavFeed.cancel()
            if (clipJob === job) clipJob = null
            throw error
        }
    }

    private fun cancelGestureClip() {
        clipJob?.cancel()
        clipJob = null
        PlayWavFeed.cancel()
    }

    private fun stageGestureWav(tag: String): Uri {
        val fileName = gestureWavAssetName(tag)
            ?: throw IOException("No clip for $tag.")
        val out = File(getApplication<Application>().cacheDir, fileName)
        try {
            getApplication<Application>().assets.open(fileName).use { input ->
                out.outputStream().use { input.copyTo(it) }
            }
        } catch (error: IOException) {
            throw IOException("Add $fileName to the app.", error)
        }
        return Uri.fromFile(out)
    }

    private fun postActionsStop(host: String) {
        val text = httpPostEmpty("http://$host:$ROBOT_HTTP_PORT/actions/stop")
        if (text.isBlank()) return
        val reply = runCatching { parseGestureActionReply(text) }.getOrNull() ?: return
        if (!reply.ok) throw IOException(gestureRefusalMessage(reply.error, reply.detail))
    }

    private fun postPlayWavStop(host: String) {
        httpPostEmpty("http://$host:$ROBOT_HTTP_PORT/play_wav/stop")
    }

    private fun httpGet(url: String): String {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 4000
            readTimeout = 4000
        }
        return try {
            val code = conn.responseCode
            val text = readBody(conn, code)
            if (code !in 200..299) throw IOException("Request failed ($code)")
            text
        } finally {
            conn.disconnect()
        }
    }

    private fun httpPost(url: String, body: JSONObject): String {
        return httpPostBytes(
            url = url,
            body = body.toString().toByteArray(StandardCharsets.UTF_8),
            contentType = "application/json",
            readTimeoutMs = 4_000,
        )
    }

    private fun httpPostEmpty(url: String): String {
        return httpPostBytes(
            url = url,
            body = ByteArray(0),
            contentType = "application/octet-stream",
            readTimeoutMs = 4_000,
        )
    }

    private fun httpPostBytes(
        url: String,
        body: ByteArray,
        contentType: String,
        readTimeoutMs: Int,
    ): String {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 8_000
            readTimeout = readTimeoutMs
            doOutput = true
            setRequestProperty("Content-Type", contentType)
            setFixedLengthStreamingMode(body.size)
        }
        return try {
            conn.outputStream.use { it.write(body) }
            val code = conn.responseCode
            val text = readBody(conn, code)
            if (code !in 200..299) throw IOException("Request failed ($code)")
            text
        } finally {
            conn.disconnect()
        }
    }

    private fun readBody(conn: HttpURLConnection, code: Int): String {
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        return stream?.bufferedReader()?.use { it.readText() }.orEmpty()
    }

    companion object {
        /** Inside the firmware's one-second walk timeout. */
        private const val HOLD_INTERVAL_MS = 500L
    }
}
