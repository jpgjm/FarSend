package com.example.farsend.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.farsend.AppGraph
import com.example.farsend.AppInfo
import com.example.farsend.data.IncomingOffer
import com.example.farsend.data.PairingEvent
import com.example.farsend.data.PairingRequest
import com.example.farsend.data.Peer
import com.example.farsend.data.ReceivedText
import com.example.farsend.data.UnpairNotice
import com.example.farsend.log.FsLog
import com.example.farsend.text.FsText
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

private const val TAG = "${AppInfo.NAME}/AppVM"

/** A snackbar the UI should show once, then report with [AppViewModel.messageShown]. */
data class UserMessage(
    val id: Long,
    val text: String,
    val action: MessageAction? = null,
    /** Stays until "×" or the action is pressed (declined pairing requests). */
    val indefinite: Boolean = false,
)

/** What the snackbar button does. */
sealed interface MessageAction {
    /** "Show": opens the history screen. */
    data object OpenHistory : MessageAction
    /** "Request again": sends the pairing request to [peer] again. */
    data class ReRequest(val peer: Peer) : MessageAction
}

/**
 * State shown over every screen: the consent dialogs, received text to copy, and messages from
 * background work (receiving started, results of our pairing requests).
 */
data class AppUiState(
    /** The first incoming "Send" awaiting consent. */
    val offer: IncomingOffer? = null,
    /** The first pairing request from another device. */
    val pairRequest: PairingRequest? = null,
    /** The first "unpaired" notice; null while a pairing request is shown (never two dialogs at once). */
    val unpairNotice: UnpairNotice? = null,
    /** Accepted text the foreground UI should copy (no TextClipboard on this platform, or it failed). */
    val textToCopy: ReceivedText? = null,
    /** The oldest message not shown yet. */
    val message: UserMessage? = null,
)

class AppViewModel(private val graph: AppGraph) : ViewModel() {

    private val messages = MutableStateFlow<List<UserMessage>>(emptyList())
    private var nextMessageId = 0L

    val uiState: StateFlow<AppUiState> = combine(
        graph.incoming.pending,
        graph.pairing.pending,
        graph.pairing.unpairNotices,
        graph.incoming.textsToCopy,
        messages,
    ) { offers, requests, notices, texts, msgs ->
        AppUiState(
            offer = offers.firstOrNull(),
            pairRequest = requests.firstOrNull(),
            unpairNotice = if (requests.isEmpty()) notices.firstOrNull() else null,
            textToCopy = texts.firstOrNull(),
            message = msgs.firstOrNull(),
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), AppUiState())

    init {
        // received text was written to the clipboard by the data layer (TextClipboard)
        viewModelScope.launch {
            graph.incoming.textCopied.collect { post(FsText.copiedToClipboard) }
        }
        // files from another device's "Send" started arriving
        viewModelScope.launch {
            graph.incoming.receiveStarted.collect { offer ->
                post(FsText.receiveStarted(offer.peerName, offer.count), MessageAction.OpenHistory)
            }
        }
        // results of our pairing requests; "declined" stays until dismissed so it isn't missed
        viewModelScope.launch {
            graph.pairing.events.collect { ev ->
                when (ev) {
                    is PairingEvent.Accepted -> post("Paired with ${ev.peer.name}.")
                    is PairingEvent.Rejected -> post(
                        "${ev.peer.name} declined pairing.", MessageAction.ReRequest(ev.peer), indefinite = true,
                    )
                    is PairingEvent.Failed -> post(
                        "Couldn't send a pairing request to ${ev.peer.name}: ${ev.reason}", MessageAction.ReRequest(ev.peer),
                    )
                }
            }
        }
    }

    private fun post(text: String, action: MessageAction? = null, indefinite: Boolean = false) {
        messages.update { it + UserMessage(nextMessageId++, text, action, indefinite) }
    }

    fun messageShown(id: Long) = messages.update { list -> list.filterNot { it.id == id } }

    fun decideOffer(token: String, accept: Boolean) = graph.incoming.decide(token, accept)

    fun decidePairing(token: String, accept: Boolean) = graph.pairing.decide(token, accept)

    fun dismissUnpairNotice(peerId: String) = graph.pairing.dismissUnpairNotice(peerId)

    /** The UI copied (or failed to copy) the queued text [token]; removes it from the queue. */
    fun textCopied(token: String, chars: Int, error: Throwable?) {
        if (error == null) FsLog.i(TAG, "clipboard: copied $chars chars (ui)")
        else FsLog.w(TAG, "clipboard: ui copy failed: $error")
        graph.incoming.consumeText(token)
    }

    fun requestPairingAgain(peer: Peer) {
        FsLog.d(TAG, "request pairing again: ${peer.name} (${peer.shortId})")
        graph.pairing.requestTo(peer)
    }
}
