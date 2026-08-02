package com.lagradost.cloudstream3.ui.player

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.mvvm.logError
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/** JSON protocol used over the WebRTC Data Channel between Host and Guest. */
@Serializable
data class WatchPartyMessage(
    val type: String,
    val position: Long? = null,
    val playing: Boolean? = null,
    val url: String? = null,
    val title: String? = null,
    val referer: String? = null,
    val headers: Map<String, String> = emptyMap(),
    val quality: Int = 0,
)

/**
 * Manages a 2-user Watch Party over a WebRTC Data Channel.
 *
 * The Cloudflare Worker is only used for signaling (SDP offers/answers and ICE relay).
 * Once the Data Channel opens, playback commands travel directly between the two phones.
 *
 * Echo-loop prevention: commands applied locally because of a remote command use
 * [PlayerEventSource.Sync] and are flagged via [lastRemoteCommandMs], so they are never
 * re-broadcast back to the peer.
 */
class WatchPartyManager(
    private val context: Context,
) {
    enum class Role { IDLE, HOST, GUEST }

    companion object {
        private const val TAG = "WatchPartyManager"
        private const val CHANNEL_LABEL = "watchparty"
        private const val POLL_ANSWER_INTERVAL_MS = 2_000L
        private const val POLL_ICE_INTERVAL_MS = 2_000L
        private const val MAX_WAIT_ANSWER_MS = 60_000L
        private const val REMOTE_ECHO_WINDOW_MS = 400L

        /** A guest session created from outside the player (Home), awaiting adoption by the player. */
        @Volatile
        var pendingGuestSession: WatchPartyManager? = null

        @Volatile
        private var factory: PeerConnectionFactory? = null

        fun ensureFactory(context: Context): PeerConnectionFactory? {
            factory?.let { return it }
            return try {
                PeerConnectionFactory.initialize(
                    PeerConnectionFactory.InitializationOptions.builder(context)
                        .setEnableInternalTracer(false)
                        .createInitializationOptions()
                )
                PeerConnectionFactory.builder().createPeerConnectionFactory().also { factory = it }
            } catch (e: Throwable) {
                logError(e)
                null
            }
        }
    }

    var role: Role = Role.IDLE
        private set
    var currentPin: String? = null
        private set
    var mediaInfo: MediaInfo? = null
        private set

    /** The active player, bound by the host fragment. */
    var player: IPlayer? = null

    /** Status callbacks (raw text or string resource id). */
    var onStatusText: ((String) -> Unit)? = null
    var onStatusRes: ((Int) -> Unit)? = null

    /** Called when the guest must switch to a different source (CHANGE_SOURCE). */
    var onChangeSource: ((MediaInfo) -> Unit)? = null

    /** Called when the peer connects / disconnects. */
    var onPeerConnected: ((Boolean) -> Unit)? = null

    /** Called when a playback sync gate opens/closes (used to show/hide the waiting overlay). */
    var onSyncGateChanged: ((Boolean) -> Unit)? = null

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private var peer: PeerConnection? = null
    private var channel: DataChannel? = null
    private val pendingIce = CopyOnWriteArrayList<IceCandidateData>()

    private val bufferedMessages = java.util.concurrent.ConcurrentLinkedQueue<WatchPartyMessage>()
    private var pendingSync: WatchPartyMessage? = null
    private var syncPendingForLoad = false
    private var playerReady = false
    private var isActive = AtomicBoolean(false)
    private var iceLoopJob: Job? = null
    @Volatile
    private var lastRemoteCommandMs = 0L

    // Double-check sync gate: after a SEEK both players pause and only resume when both are ready.
    private var gateActive = false
    private var isLocalReady = false
    private var isRemoteReady = false
    private var pendingResumePlaying = false
    private var bufferingSent = false

    val isConnected: Boolean
        get() = channel?.state() == DataChannel.State.OPEN

    val isGuest: Boolean
        get() = role == Role.GUEST

    /** Bind a player and the UI callbacks. Called by the hosting fragment. */
    fun bind(
        player: IPlayer?,
        onStatusText: ((String) -> Unit)? = null,
        onStatusRes: ((Int) -> Unit)? = null,
        onChangeSource: ((MediaInfo) -> Unit)? = null,
        onPeerConnected: ((Boolean) -> Unit)? = null,
        onSyncGateChanged: ((Boolean) -> Unit)? = null,
    ) {
        this.player = player
        this.onStatusText = onStatusText
        this.onStatusRes = onStatusRes
        this.onChangeSource = onChangeSource
        this.onPeerConnected = onPeerConnected
        this.onSyncGateChanged = onSyncGateChanged
        if (isGuest) {
            playerReady = false
            syncPendingForLoad = true
        }
    }

    /** Called by the host fragment when the player starts loading a new source. */
    fun onSourceLoaded() {
        if (!isGuest) return
        playerReady = false
        syncPendingForLoad = true
    }

    /** Called by the host fragment whenever the player status changes (used to detect readiness). */
    fun onPlayerStatusChanged() {
        if (!isGuest) return
        val p = player ?: return
        if (!playerReady && p.getDuration() != null) {
            playerReady = true
            if (syncPendingForLoad) {
                syncPendingForLoad = false
                applyPendingSync()
            }
            drainBuffer()
        }
    }

    /** Called by the host fragment for every player event (with source preserved). */
    fun handlePlayerEvent(event: PlayerEvent) {
        if (role == Role.IDLE || !isConnected) return
        // Playback status is local state, must be handled before the anti-echo window.
        if (event is StatusEvent) {
            handleStatus(event)
            return
        }
        if (System.currentTimeMillis() - lastRemoteCommandMs < REMOTE_ECHO_WINDOW_MS) return
        when (event) {
            is PlayEvent -> {
                // While gated, a stray play (e.g. the scrubber auto-resume) must not start playback.
                if (gateActive && event.source != PlayerEventSource.Sync) {
                    player?.handleEvent(CSPlayerEvent.Pause, PlayerEventSource.Sync)
                }
                if (event.source == PlayerEventSource.UI) {
                    if (gateActive) cancelGate()
                    send("PLAY")
                }
            }
            is PauseEvent -> if (event.source == PlayerEventSource.UI) {
                if (gateActive) cancelGate()
                send("PAUSE")
            }
            is PositionEvent -> if (event.source == PlayerEventSource.UI && event.toMs >= 0L) {
                startGate()
                send(
                    WatchPartyMessage(
                        type = "SEEK",
                        position = event.toMs,
                        playing = pendingResumePlaying,
                    )
                )
            }
            else -> Unit
        }
    }

    /** Handles the local player buffering/ready transitions while a sync gate is active. */
    private fun handleStatus(event: StatusEvent) {
        if (!gateActive) return
        when (event.isPlaying) {
            CSPlayerLoading.IsBuffering -> {
                if (!bufferingSent) {
                    bufferingSent = true
                    send("BUFFERING")
                }
            }
            CSPlayerLoading.IsPlaying, CSPlayerLoading.IsPaused -> {
                if (bufferingSent && !isLocalReady) {
                    isLocalReady = true
                    send("READY")
                    checkAndResume()
                }
            }
            else -> Unit
        }
    }

    /** Called when the (local) user seeks: pause and wait for both peers to be ready. */
    private fun startGate() {
        gateActive = true
        isLocalReady = false
        isRemoteReady = false
        bufferingSent = false
        pendingResumePlaying = player?.getIsPlaying() == true
        player?.handleEvent(CSPlayerEvent.Pause, PlayerEventSource.Sync)
        notifyGate()
        scheduleGateTimers()
    }

    /** Called when a remote SEEK is applied: seek, pause and wait for both peers. */
    private fun startGateFromRemote(playing: Boolean) {
        gateActive = true
        isLocalReady = false
        isRemoteReady = false
        bufferingSent = false
        pendingResumePlaying = playing
        notifyGate()
        scheduleGateTimers()
    }

    private fun checkAndResume() {
        if (!gateActive || !isLocalReady || !isRemoteReady) return
        gateActive = false
        isLocalReady = false
        isRemoteReady = false
        notifyGate()
        if (pendingResumePlaying) {
            player?.handleEvent(CSPlayerEvent.Play, PlayerEventSource.Sync)
        } else {
            player?.handleEvent(CSPlayerEvent.Pause, PlayerEventSource.Sync)
        }
    }

    private fun cancelGate() {
        if (!gateActive) return
        gateActive = false
        isLocalReady = false
        isRemoteReady = false
        notifyGate()
    }

    private fun notifyGate() {
        mainHandler.post { onSyncGateChanged?.invoke(gateActive) }
    }

    private fun scheduleGateTimers() {
        // No buffering status within 500ms means the seek completed instantly (already buffered).
        mainHandler.postDelayed({
            if (!gateActive || isLocalReady) return@postDelayed
            if (!bufferingSent) {
                isLocalReady = true
                send("READY")
            }
            checkAndResume()
        }, 500)
        // Absolute safety: never leave both players stuck paused waiting on a lost message.
        mainHandler.postDelayed({
            if (!gateActive) return@postDelayed
            isLocalReady = true
            isRemoteReady = true
            checkAndResume()
        }, 3_000)
    }

    /** Called by the host fragment when the (host) user changes source/mirror/episode. */
    fun onLocalSourceChanged(mediaInfo: MediaInfo) {
        if (role != Role.HOST || !isConnected) return
        send(
            WatchPartyMessage(
                type = "CHANGE_SOURCE",
                position = mediaInfo.position,
                playing = player?.getIsPlaying() == true,
                url = mediaInfo.url,
                title = mediaInfo.title,
                referer = mediaInfo.referer,
                headers = mediaInfo.headers,
                quality = mediaInfo.quality,
            )
        )
    }

    /** Host: create a room and share the PIN once the offer is posted to the worker. */
    fun createRoom(mediaInfo: MediaInfo, onResult: (Boolean, String?) -> Unit) {
        if (role != Role.IDLE) return
        role = Role.HOST
        this.mediaInfo = mediaInfo
        isActive.set(true)
        val factory = ensureFactory(context)
        val pc = createPeer(factory)
        if (pc == null) {
            role = Role.IDLE
            isActive.set(false)
            onResult(false, null)
            return
        }
        this.peer = pc

        val dc = pc.createDataChannel(CHANNEL_LABEL, DataChannel.Init())
        this.channel = dc
        registerChannelObserver(dc)

        pc.createOffer(object : SdpObserver {
            override fun onCreateSuccess(desc: SessionDescription) {
                pc.setLocalDescription(
                    object : SdpObserver {
                        override fun onSetSuccess() {
                            scope.launch {
                                // Give ICE a moment to gather a few candidates before signaling.
                                delay(2_500L)
                                val candidates = pendingIce.toList()
                                val res = WatchPartySignaling.createRoom(desc.description, candidates, mediaInfo)
                                pendingIce.removeAll(candidates)
                                if (res.success && res.pin != null) {
                                    currentPin = res.pin
                                    startIceLoop(res.pin, from = "host")
                                    mainHandler.post {
                                        onStatusRes?.invoke(R.string.watch_party_waiting)
                                        onResult(true, res.pin)
                                    }
                                    pollForAnswer(res.pin)
                                } else {
                                    mainHandler.post {
                                        onStatusRes?.invoke(R.string.watch_party_error)
                                        onResult(false, null)
                                    }
                                    releaseInternal()
                                }
                            }
                        }

                        override fun onSetFailure(error: String) {
                            logError(Exception(error))
                            onResult(false, null)
                        }

                        override fun onCreateSuccess(sdp: SessionDescription) {}
                        override fun onCreateFailure(error: String) {
                            logError(Exception(error))
                            onResult(false, null)
                        }
                    },
                    desc,
                )
            }

            override fun onSetSuccess() {}
            override fun onSetFailure(error: String) { logError(Exception(error)); onResult(false, null) }
            override fun onCreateFailure(error: String) { logError(Exception(error)); onResult(false, null) }
        }, MediaConstraints())
    }

    /** Guest: join a room by PIN and (asynchronously) establish the Data Channel. */
    fun joinRoom(pin: String, onResult: (Boolean, MediaInfo?) -> Unit) {
        if (role != Role.IDLE) return
        role = Role.GUEST
        currentPin = pin
        isActive.set(true)
        val factory = ensureFactory(context)
        val pc = createPeer(factory)
        if (pc == null) {
            role = Role.IDLE
            isActive.set(false)
            onResult(false, null)
            return
        }
        this.peer = pc

        scope.launch {
            val res = WatchPartySignaling.joinRoom(pin)
            if (!res.success || res.sdpOffer == null) {
                mainHandler.post {
                    onStatusRes?.invoke(R.string.watch_party_room_not_found)
                    onResult(false, null)
                }
                releaseInternal()
                return@launch
            }
            this@WatchPartyManager.mediaInfo = res.mediaInfo
            res.iceCandidates.forEach { mainHandler.post { addIceCandidate(it) } }
            startIceLoop(pin, from = "guest")

            mainHandler.post {
                onStatusRes?.invoke(R.string.watch_party_connecting)
                onResult(true, res.mediaInfo)
                val answer = SessionDescription(SessionDescription.Type.OFFER, res.sdpOffer)
                pc.setRemoteDescription(setObserver {
                    pc.createAnswer(object : SdpObserver {
                        override fun onCreateSuccess(answerDesc: SessionDescription) {
                            pc.setLocalDescription(
                                setObserver {
                                    scope.launch {
                                        WatchPartySignaling.sendAnswer(pin, answerDesc.description, emptyList())
                                    }
                                },
                                answerDesc,
                            )
                        }

                        override fun onSetSuccess() {}
                        override fun onSetFailure(error: String) { logError(Exception(error)) }
                        override fun onCreateFailure(error: String) { logError(Exception(error)) }
                    }, MediaConstraints())
                }, answer)
            }
        }
    }

    private fun pollForAnswer(pin: String) {
        scope.launch {
            val start = System.currentTimeMillis()
            while (this@WatchPartyManager.isActive.get() && System.currentTimeMillis() - start < MAX_WAIT_ANSWER_MS) {
                val res = WatchPartySignaling.pollAnswer(pin)
                if (res.success && res.sdpAnswer != null) {
                    val pc = peer ?: return@launch
                    mainHandler.post {
                        pc.setRemoteDescription(
                            setObserver(),
                            SessionDescription(SessionDescription.Type.ANSWER, res.sdpAnswer),
                        )
                    }
                    res.iceCandidates.forEach { mainHandler.post { addIceCandidate(it) } }
                    return@launch
                }
                delay(POLL_ANSWER_INTERVAL_MS)
            }
        }
    }

    private fun startIceLoop(pin: String, from: String) {
        iceLoopJob?.cancel()
        iceLoopJob = scope.launch {
            while (this@WatchPartyManager.isActive.get()) {
                val own = pendingIce.toList()
                if (own.isNotEmpty()) {
                    WatchPartySignaling.addIce(pin, from, own)
                    pendingIce.removeAll(own)
                }
                val remoteFrom = if (from == "host") "guest" else "host"
                val remote = WatchPartySignaling.pollIce(pin, remoteFrom)
                remote.forEach { mainHandler.post { addIceCandidate(it) } }
                delay(POLL_ICE_INTERVAL_MS)
            }
        }
    }

    private fun createPeer(factory: PeerConnectionFactory?): PeerConnection? {
        if (factory == null) return null
        val servers = mutableListOf(
            PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer(),
            PeerConnection.IceServer.builder("stun:stun1.l.google.com:19302").createIceServer(),
        )
        val config = PeerConnection.RTCConfiguration(servers)
        return factory.createPeerConnection(config, object : PeerConnection.Observer {
            override fun onSignalingChange(state: PeerConnection.SignalingState) {}
            override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) {}
            override fun onIceConnectionReceivingChange(receiving: Boolean) {}
            override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) {}
            override fun onIceCandidate(candidate: IceCandidate) {
                pendingIce.add(
                    IceCandidateData(candidate.sdpMid, candidate.sdpMLineIndex, candidate.sdp)
                )
            }
            override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>) {}
            override fun onAddStream(stream: MediaStream) {}
            override fun onRemoveStream(stream: MediaStream) {}
            override fun onDataChannel(dc: DataChannel) {
                mainHandler.post {
                    channel = dc
                    registerChannelObserver(dc)
                }
            }
            override fun onRenegotiationNeeded() {}
            override fun onAddTrack(receiver: RtpReceiver, mediaStreams: Array<MediaStream>) {}
            override fun onTrack(transceiver: RtpTransceiver) {}
            override fun onConnectionChange(state: PeerConnection.PeerConnectionState) {}
        })
    }

    private fun registerChannelObserver(dc: DataChannel) {
        dc.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(previousAmount: Long) {}
            override fun onStateChange() {
                val state = dc.state()
                mainHandler.post {
                    when (state) {
                        DataChannel.State.OPEN -> {
                            onStatusRes?.invoke(R.string.watch_party_connected)
                            onPeerConnected?.invoke(true)
                            if (role == Role.HOST) sendSyncState()
                            else send(WatchPartyMessage(type = "SYNC_REQUEST"))
                        }

                        DataChannel.State.CLOSED, DataChannel.State.CLOSING -> {
                            onPeerConnected?.invoke(false)
                        }

                        else -> Unit
                    }
                }
            }

            override fun onMessage(buffer: DataChannel.Buffer) {
                if (buffer.binary) return
                val data = try {
                    StandardCharsets.UTF_8.decode(buffer.data).toString()
                } catch (e: Exception) {
                    return
                }
                handleMessage(data)
            }
        })
    }

    private fun handleMessage(data: String) {
        val msg = try {
            json.decodeFromString<WatchPartyMessage>(data)
        } catch (e: Exception) {
            logError(e)
            return
        }
        mainHandler.post { processMessage(msg) }
    }

    private fun processMessage(msg: WatchPartyMessage) {
        if (msg.type == "LEAVE_ROOM") {
            onPeerLeft()
            return
        }
        if (player == null || (isGuest && !playerReady)) {
            bufferedMessages.add(msg)
            return
        }
        handleNow(msg)
    }

    private fun handleNow(msg: WatchPartyMessage) {
        when (msg.type) {
            "SYNC_REQUEST" -> if (role == Role.HOST) sendSyncState()
            "SYNC_STATE" -> {
                pendingSync = msg
                applyPendingSync()
            }

            "PLAY" -> {
                if (gateActive) cancelGate()
                applyRemote { player?.handleEvent(CSPlayerEvent.Play, PlayerEventSource.Sync) }
            }

            "PAUSE" -> {
                if (gateActive) cancelGate()
                applyRemote { player?.handleEvent(CSPlayerEvent.Pause, PlayerEventSource.Sync) }
            }

            "SEEK" -> {
                msg.position?.let { pos ->
                    applyRemote {
                        player?.handleEvent(CSPlayerEvent.Pause, PlayerEventSource.Sync)
                        player?.seekTo(pos, PlayerEventSource.Sync)
                    }
                }
                startGateFromRemote(msg.playing == true)
                send("BUFFERING")
            }

            "BUFFERING" -> {
                isRemoteReady = false
                applyRemote { player?.handleEvent(CSPlayerEvent.Pause, PlayerEventSource.Sync) }
            }

            "READY" -> {
                isRemoteReady = true
                checkAndResume()
            }

            "CHANGE_SOURCE" -> {
                pendingSync = msg.copy(type = "SYNC_STATE")
                msg.url?.let { url ->
                    onChangeSource?.invoke(
                        MediaInfo(
                            url = url,
                            title = msg.title,
                            position = msg.position ?: 0L,
                            referer = msg.referer,
                            headers = msg.headers,
                            quality = msg.quality,
                        )
                    )
                }
            }
        }
    }

    private fun drainBuffer() {
        while (true) {
            val msg = bufferedMessages.poll() ?: break
            handleNow(msg)
        }
    }

    private fun applyPendingSync() {
        val msg = pendingSync ?: return
        val p = player ?: return
        lastRemoteCommandMs = System.currentTimeMillis()
        msg.position?.let { p.seekTo(it, PlayerEventSource.Sync) }
        val playing = msg.playing == true
        if (playing) {
            p.handleEvent(CSPlayerEvent.Play, PlayerEventSource.Sync)
        } else {
            p.handleEvent(CSPlayerEvent.Pause, PlayerEventSource.Sync)
        }
    }

    private fun sendSyncState() {
        val p = player ?: return
        send(
            WatchPartyMessage(
                type = "SYNC_STATE",
                position = p.getPosition() ?: 0L,
                playing = p.getIsPlaying(),
            )
        )
    }

    private fun applyRemote(block: () -> Unit) {
        lastRemoteCommandMs = System.currentTimeMillis()
        block()
    }

    private fun onPeerLeft() {
        onStatusRes?.invoke(R.string.watch_party_friend_left)
        onPeerConnected?.invoke(false)
        releaseInternal()
    }

    private fun send(type: String, position: Long? = null) {
        send(WatchPartyMessage(type = type, position = position))
    }

    private fun send(msg: WatchPartyMessage) {
        val ch = channel ?: return
        if (ch.state() != DataChannel.State.OPEN) return
        try {
            val bytes = json.encodeToString(msg).toByteArray(StandardCharsets.UTF_8)
            ch.send(DataChannel.Buffer(ByteBuffer.wrap(bytes), false))
        } catch (e: Exception) {
            logError(e)
        }
    }

    private fun addIceCandidate(data: IceCandidateData) {
        val pc = peer ?: return
        try {
            pc.addIceCandidate(IceCandidate(data.sdpMid, data.sdpMLineIndex, data.sdp))
        } catch (e: Exception) {
            logError(e)
        }
    }

    private fun setObserver(onSuccess: () -> Unit = {}): SdpObserver = object : SdpObserver {
        override fun onSetSuccess() { onSuccess() }
        override fun onSetFailure(error: String) { logError(Exception(error)) }
        override fun onCreateSuccess(desc: SessionDescription) {}
        override fun onCreateFailure(error: String) { logError(Exception(error)) }
    }

    /** Send LEAVE_ROOM (if connected) and tear everything down. */
    fun release() {
        val pin = currentPin
        if (isConnected) send(WatchPartyMessage(type = "LEAVE_ROOM"))
        if (pin != null) scope.launch { WatchPartySignaling.closeRoom(pin) }
        releaseInternal()
    }

    private fun releaseInternal() {
        isActive.set(false)
        gateActive = false
        isLocalReady = false
        isRemoteReady = false
        notifyGate()
        iceLoopJob?.cancel()
        iceLoopJob = null
        scope.cancel()
        try {
            channel?.close()
        } catch (_: Exception) {
        }
        channel = null
        try {
            peer?.close()
        } catch (_: Exception) {
        }
        peer = null
        if (pendingGuestSession === this) pendingGuestSession = null
        role = Role.IDLE
        currentPin = null
        player = null
    }
}
