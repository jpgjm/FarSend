package com.example.farsend.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.farsend.AppGraph
import com.example.farsend.AppInfo
import com.example.farsend.data.Peer
import com.example.farsend.data.PeerPresence
import com.example.farsend.data.Presence
import com.example.farsend.log.FsLog
import com.example.farsend.net.IrohNode
import com.example.farsend.proto.SendItem
import com.example.farsend.text.FsText
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update

private const val TAG = "${AppInfo.NAME}/HomeVM"

/** Everything the home screen (Device Hub and Settings tabs) shows. */
data class HomeUiState(
    val status: IrohNode.Status = IrohNode.Status.Stopped,
    /** The node is stopping (the Restart button is disabled meanwhile). */
    val stopping: Boolean = false,
    val endpointId: String = "",
    /** Name other devices see: the custom name, or the default (model name) when it is empty. */
    val deviceName: String = "",
    /** The custom name as typed (empty = default). */
    val customName: String = "",
    val defaultDeviceName: String = "",
    val peers: List<Peer> = emptyList(),
    /** Devices we requested that haven't approved yet (not in [peers]). */
    val pendingOut: List<Peer> = emptyList(),
    val presence: Map<String, PeerPresence> = emptyMap(),
    /** An online check round is running. */
    val checking: Boolean = false,
    val relay: String = "",
    /** A custom relay is set and the node is connected to it. */
    val relayUsable: Boolean = false,
    val alwaysListen: Boolean = false,
    val autoAccept: Boolean = false,
    val keepScreenOn: Boolean = false,
    val keepAliveAudio: Boolean = false,
    /** "Reset device ID" is running. */
    val resetting: Boolean = false,
    /** The oldest message not shown yet (report with [HomeViewModel.messageShown]). */
    val message: UserMessage? = null,
)

class HomeViewModel(private val graph: AppGraph) : ViewModel() {
    private val settings = graph.settings
    private val checking = MutableStateFlow(false)
    private val messages = MutableStateFlow<List<UserMessage>>(emptyList())
    private var nextMessageId = 0L

    private data class Identity(val endpointId: String, val customName: String)
    private data class Switches(val alwaysListen: Boolean, val autoAccept: Boolean, val keepScreenOn: Boolean, val keepAliveAudio: Boolean)
    private data class Node(val status: IrohNode.Status, val stopping: Boolean, val relay: String, val resetting: Boolean)
    private data class Devices(val peers: List<Peer>, val outgoing: List<Peer>, val presence: Map<String, PeerPresence>, val checking: Boolean)

    private val identity: Flow<Identity> =
        combine(settings.endpointIdFlow, settings.customDeviceName, ::Identity)
    private val switches: Flow<Switches> = combine(
        settings.alwaysListen, settings.autoAcceptIncoming, settings.keepScreenOn, settings.keepAliveAudio, ::Switches,
    )
    private val node: Flow<Node> = combine(
        graph.node.status, graph.node.stopping, settings.relayUrl, graph.pairing.resetting, ::Node,
    )
    private val devices: Flow<Devices> = combine(
        settings.peers, graph.pairing.outgoing, graph.presence.states, checking, ::Devices,
    )

    val uiState: StateFlow<HomeUiState> = combine(identity, switches, node, devices, messages) { id, sw, n, d, msgs ->
        HomeUiState(
            status = n.status,
            stopping = n.stopping,
            endpointId = id.endpointId,
            deviceName = id.customName.ifBlank { settings.defaultDeviceName },
            customName = id.customName,
            defaultDeviceName = settings.defaultDeviceName,
            peers = d.peers,
            pendingOut = d.outgoing.filter { o -> d.peers.none { it.id == o.id } },
            presence = d.presence,
            checking = d.checking,
            relay = n.relay,
            relayUsable = relayUsable(n.relay, n.status),
            alwaysListen = sw.alwaysListen,
            autoAccept = sw.autoAccept,
            keepScreenOn = sw.keepScreenOn,
            keepAliveAudio = sw.keepAliveAudio,
            resetting = n.resetting,
            message = msgs.firstOrNull(),
        )
    }.onEach { logRelay(it) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), HomeUiState())

    private var lastRelayLog: Pair<String, Boolean>? = null
    private fun logRelay(s: HomeUiState) {
        val now = s.relay to s.relayUsable
        if (now != lastRelayLog) {
            lastRelayLog = now
            FsLog.d(TAG, "relay usable: ${s.relayUsable} (relay=${s.relay} status=${s.status})")
        }
    }

    private fun post(text: String) {
        messages.update { it + UserMessage(nextMessageId++, text) }
    }

    fun messageShown(id: Long) = messages.update { list -> list.filterNot { it.id == id } }

    /**
     * Checks which paired devices are online every [Presence.INTERVAL_MS] until cancelled.
     * The screen runs it only while it is visible (lifecycle STARTED).
     */
    suspend fun runPresenceChecks() {
        FsLog.d(TAG, "presence checks on (${settings.peers.value.size} devices)")
        try {
            while (true) {
                checking.value = true
                try {
                    graph.presence.checkAll()
                } finally {
                    checking.value = false
                }
                delay(Presence.INTERVAL_MS)
            }
        } finally {
            FsLog.d(TAG, "presence checks off")
        }
    }

    fun restartNode() = graph.node.requestRestart()

    fun setRelayUrl(url: String) {
        settings.setRelayUrl(url)
        graph.node.requestRestartNow()
    }

    fun setDeviceName(name: String) = settings.setDeviceName(name)

    fun setAlwaysListen(on: Boolean) = settings.setAlwaysListen(on)

    fun setAutoAccept(on: Boolean) {
        FsLog.d(TAG, "autoAccept switch -> $on")
        settings.setAutoAcceptIncoming(on)
    }

    fun setKeepScreenOn(on: Boolean) = settings.setKeepScreenOn(on)

    fun setKeepAliveAudio(on: Boolean) = settings.setKeepAliveAudio(on)

    /**
     * "Add device". Adding only sends a request; the peer becomes paired once the other device
     * allows it (nothing is kept if declined or undelivered). An already paired peer is just renamed.
     */
    fun addPeer(peer: Peer) {
        if (settings.isPaired(peer.id)) {
            settings.addPeer(peer)
        } else {
            FsLog.i(TAG, "add peer -> pair request only: ${peer.name} (${peer.shortId})")
            post("Pairing request sent. Waiting for the other device to approve.")
        }
        graph.pairing.requestTo(peer)
    }

    fun unpair(peer: Peer) {
        FsLog.i(TAG, "unpair confirmed by user: ${peer.name} (${peer.shortId})")
        graph.pairing.unpair(peer)
    }

    /** Tells every paired device, makes a new key and restarts the node (runs in the app scope). */
    fun resetIdentity() {
        FsLog.i(TAG, "reset device ID confirmed by user (${settings.peers.value.size} paired)")
        graph.pairing.startResetIdentity { notReached -> post(FsText.resetIdDone(notReached)) }
    }

    fun send(peer: Peer, items: List<SendItem>, texts: List<String> = emptyList(), onFinished: () -> Unit = {}) =
        graph.transfers.send(peer, items, texts, onFinished)
}

/** Normalizes relay URLs for comparison (trailing / and ., case; iroh may add the FQDN dot). */
internal fun normalizeRelayUrl(s: String): String = s.trim().trimEnd('/', '.').lowercase()

/** A custom relay is set, the node is online, and its home relay is that URL. */
internal fun relayUsable(relay: String, status: IrohNode.Status): Boolean =
    relay.isNotBlank() && status is IrohNode.Status.Online &&
        normalizeRelayUrl(status.homeRelay ?: "") == normalizeRelayUrl(relay)
