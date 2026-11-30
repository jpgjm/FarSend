package com.example.farsend.data

import com.example.farsend.text.FsText
import com.example.farsend.AppInfo
import com.example.farsend.log.FsLog
import com.example.farsend.platform.FsLock
import com.example.farsend.proto.DownloadSink
import com.example.farsend.proto.DownloadTargets
import com.example.farsend.proto.OfferItem
import com.example.farsend.proto.OfferResponse
import com.example.farsend.proto.ProtocolException
import com.example.farsend.proto.PushHandler
import com.example.farsend.proto.SinkResult
import com.example.farsend.proto.Wire
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import com.example.farsend.platform.ioDispatcher

private const val TAG = "${AppInfo.NAME}/Incoming"

/** "Send" offer from the other device (awaiting consent). Shown in a UI dialog and platform notification. */
data class IncomingOffer(
    val token: String,
    val peerId: String,
    val peerName: String,
    val items: List<OfferItem>,
    /** Texts for the clipboard (not saved to files). */
    val texts: List<String> = emptyList(),
) {
    val totalBytes: Long get() = items.sumOf { it.size }
    val count: Int get() = items.size
    val isTextOnly: Boolean get() = items.isEmpty() && texts.isNotEmpty()
}

/** Accepted text. Copied by [TextClipboard] (or, without one, by the UI); the UI shows a snackbar. */
data class ReceivedText(val token: String, val peerName: String, val text: String)

/**
 * Tells the platform about pending offers (for notifications in the background).
 * Android: notification with "Accept" / "Decline" buttons / iOS: local notification (with buttons) /
 * desktop: bring the window to front and show a tray notification.
 */
interface IncomingNotifier {
    fun onOffer(offer: IncomingOffer) {}

    /** Called on accept, decline or timeout (to remove the notification). */
    fun onOfferResolved(token: String) {}

    /**
     * Text accepted (manually or automatically) and left for the foreground UI (App) to copy:
     * there is no [TextClipboard] (iOS) or writing it failed. For a notification prompting "open to copy"
     * when the app isn't in front.
     */
    fun onTextAccepted(text: ReceivedText) {}

    /**
     * Text was written to the clipboard by [TextClipboard] (no UI needed). [auto] is true for
     * "Accept without asking". The foreground UI shows a snackbar; the platform can announce it otherwise.
     */
    fun onTextCopied(text: ReceivedText, auto: Boolean) {}

    /**
     * Files auto-accepted with "Accept without asking" ON. No consent notification/dialog appears,
     * so this announces the start of receiving in the background (iOS: local notification; not needed on Android, which shows a transfer notification).
     */
    fun onFilesAutoAccepted(offer: IncomingOffer) {}

    /**
     * Text auto-accepted with "Accept without asking" ON and left for the UI to copy (called after
     * [onTextAccepted]; not called when [TextClipboard] copied it, see [onTextCopied]). No dialog appears,
     * so the platform can announce it (Windows: tray notification asking to open the window).
     */
    fun onTextAutoAccepted(text: ReceivedText) {}
}

/**
 * Receiving side of "Send".
 *  - OFFER: awaits consent (accepted at once if "Accept without asking" is ON). The sender polls OFFER_STATUS.
 *    No decision within 120 s counts as declined.
 *  - PUT: saves only relPaths of an accepted token to <save to>/<peer name>/<relPath> (DownloadTargets: the "Save to" folder).
 *    Partial files go to .farsend-part and are renamed on completion ("name (1).ext" on a clash).
 *  - Progress goes to the Transfers receive batch (one send = one row).
 *  - If no PUT arrives for 90 s after accepting, it's closed as interrupted (sender cancelled or disconnected).
 */
class Incoming(
    private val settings: Settings,
    private val targets: DownloadTargets,
    private val transfers: Transfers,
    private val scope: CoroutineScope,
    private val guardFactory: TransferGuardFactory? = null,
    /** Copies accepted text without the UI. Null: the UI copies it (iOS). */
    private val clipboard: TextClipboard? = null,
) {
    var notifier: IncomingNotifier = object : IncomingNotifier {}

    private class CopyRequest(val text: ReceivedText, val auto: Boolean)

    /** Accepted texts waiting for [clipboard]. One consumer, so texts are copied in the order they were accepted. */
    private val copyQueue = Channel<CopyRequest>(Channel.UNLIMITED)

    init {
        if (clipboard != null) {
            scope.launch(ioDispatcher) {
                for (req in copyQueue) {
                // one failing request (or notifier) must not stop the loop: later texts would never be copied
                try {
                    copyToClipboard(clipboard, req)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    FsLog.e(TAG, "clipboard: unexpected error for ${req.text.peerName}: $e")
                }
            }
            }
        }
    }

    private class Batch(
        val offer: IncomingOffer,
    ) {
        var status: Int = Wire.OFFER_PENDING
        var transferId: Int = -1
        /** relPath -> bytes received (size when complete). */
        val progress = HashMap<String, Long>()
        val done = HashSet<String>()
        var lastSaved: String = ""
        var watchdog: Job? = null
        var guard: TransferGuard? = null
        val throttle = ProgressThrottle()
        var closed = false
    }

    private val batches = HashMap<String, Batch>()
    private val lock = FsLock()

    private val _pending = MutableStateFlow<List<IncomingOffer>>(emptyList())
    /** Pending offers (oldest first). The UI shows the first one in a dialog. */
    val pending: StateFlow<List<IncomingOffer>> = _pending.asStateFlow()

    private val _textsToCopy = MutableStateFlow<List<ReceivedText>>(emptyList())
    /**
     * Accepted texts left for the UI to copy (oldest first): only when there is no [TextClipboard] (iOS)
     * or writing it failed. App copies from the front and removes via consumeText() while in the foreground
     * (texts accepted in the background: on return).
     */
    val textsToCopy: StateFlow<List<ReceivedText>> = _textsToCopy.asStateFlow()

    private val _receiveStarted = MutableSharedFlow<IncomingOffer>(extraBufferCapacity = 8)
    /** Files from an accepted offer started arriving (manual or automatic accept). The UI shows a snackbar. */
    val receiveStarted: SharedFlow<IncomingOffer> = _receiveStarted

    private val _textCopied = MutableSharedFlow<ReceivedText>(extraBufferCapacity = 8)
    /** Text that [TextClipboard] wrote to the clipboard. The UI shows "Copied to the clipboard." */
    val textCopied: SharedFlow<ReceivedText> = _textCopied

    fun consumeText(token: String) {
        _textsToCopy.update { list -> list.filterNot { it.token == token } }
    }

    /** Decision from the UI or a notification. */
    fun decide(token: String, accept: Boolean, fromUi: Boolean = true) {
        val batch = lock.withLock { batches[token] } ?: run {
            FsLog.d(TAG, "decide: unknown token ${token.take(8)}")
            notifier.onOfferResolved(token)
            return
        }
        val changed = lock.withLock {
            if (batch.status != Wire.OFFER_PENDING) {
                false
            } else {
                batch.status = if (accept) Wire.OFFER_ACCEPTED else Wire.OFFER_REJECTED
                true
            }
        }
        if (!changed) return
        _pending.update { list -> list.filterNot { it.token == token } }
        notifier.onOfferResolved(token)
        val offer = batch.offer
        if (accept) {
            FsLog.i(TAG, "accepted ${offer.count} items, ${offer.texts.size} texts from ${offer.peerName} (${if (fromUi) "manual" else "auto"})")
            // Texts go to the clipboard, not files: written directly when the platform can
            // (works with the window minimized or the app in the background), otherwise by the UI
            for ((i, t) in offer.texts.withIndex()) {
                val rt = ReceivedText(if (i == 0) offer.token else "${offer.token}#$i", offer.peerName, t)
                if (clipboard != null) {
                    copyQueue.trySend(CopyRequest(rt, auto = !fromUi))
                } else {
                    leaveForUi(rt, auto = !fromUi)
                }
            }
            if (offer.items.isEmpty()) {
                // Text only: nothing to receive, so done at once (the sender stops on ACCEPTED)
                finish(batch, success = true, report = false)
                return
            }
            batch.transferId = transfers.beginReceive(
                offer.peerName, offer.items.map { it.relPath.substringAfterLast('/') }, offer.totalBytes,
            ) { cancelBatch(token) }
            // iOS background protection (including the BGContinuedProcessingTask system progress UI).
            // Requested for auto-accept too: if it only happened on manual accept (fromUi),
            // "Accept without asking" ON never showed "Receiving files". While the app is in the foreground the request succeeds
            // from any thread (Bridge dispatches synchronously to main), so auto-accept requests it too.
            // If the request fails in the background, only the first stage (about 30 s) applies.
            batch.guard = guardFactory?.begin(
                FsText.receivingFiles, "${Transfers.batchLabel(offer.items.map { it.relPath.substringAfterLast('/') })} (${offer.peerName})",
            ) { cancelBatch(token) }
            FsLog.d(TAG, "receive guard ${if (batch.guard != null) "started" else "unavailable"} (${if (fromUi) "manual" else "auto"})")
            if (!fromUi) {
                // Auto-accept: no consent notification, so in the background the platform announces the start of receiving
                notifier.onFilesAutoAccepted(offer)
            }
            _receiveStarted.tryEmit(offer)
            touch(batch)
        } else {
            FsLog.i(TAG, "rejected ${offer.count} items from ${offer.peerName}")
            // Keep for a while so the sender's polling can read the decline, then remove
            scope.launch {
                delay(Consent.DECISION_KEEP_MS)
                lock.withLock { batches.remove(token) }
            }
        }
    }

    /** Per-peer receiver (from FileServer). */
    fun handlerFor(peerId: String): PushHandler = PeerHandler(peerId)

    private inner class PeerHandler(private val peerId: String) : PushHandler {
        private val peerName: String get() = settings.peerName(peerId)

        override suspend fun offer(items: List<OfferItem>, texts: List<String>): OfferResponse {
            if (items.isEmpty() && texts.isEmpty()) throw ProtocolException("empty offer")
            for (it in items) {
                validateRelPath(it.relPath)
                if (it.size < 0) throw ProtocolException("bad size")
            }
            // Replace any pending offer from the same peer (resend)
            lock.withLock {
                batches.values.filter { it.offer.peerId == peerId && it.status == Wire.OFFER_PENDING }
                    .forEach { old ->
                        old.status = Wire.OFFER_REJECTED
                        _pending.update { list -> list.filterNot { it.token == old.offer.token } }
                        notifier.onOfferResolved(old.offer.token)
                    }
            }
            val token = Consent.newToken()
            val offer = IncomingOffer(token, peerId, peerName, items, texts)
            val batch = Batch(offer)
            lock.withLock { batches[token] = batch }
            FsLog.i(TAG, "offer from $peerName: ${items.size} items, ${offer.totalBytes} bytes, ${texts.size} texts (token=${token.take(8)})")

            if (settings.autoAcceptIncoming.value) {
                decide(token, accept = true, fromUi = false)
            } else {
                _pending.update { it + offer }
                notifier.onOffer(offer)
                scope.launch {
                    delay(Transfers.CONSENT_TIMEOUT_MS)
                    val still = lock.withLock { batch.status == Wire.OFFER_PENDING }
                    if (still) {
                        FsLog.w(TAG, "offer from $peerName timed out (no decision)")
                        decide(token, accept = false, fromUi = false)
                    }
                }
            }
            return OfferResponse(token, lock.withLock { batch.status })
        }

        override suspend fun offerStatus(token: String): OfferResponse {
            val batch = lock.withLock { batches[token] } ?: throw ProtocolException("unknown token")
            if (batch.offer.peerId != peerId) throw ProtocolException("unknown token")
            return OfferResponse(token, lock.withLock { batch.status })
        }

        override suspend fun sinkFor(token: String, relPath: String, size: Long): DownloadSink {
            val batch = lock.withLock { batches[token] } ?: throw ProtocolException("unknown token")
            if (batch.offer.peerId != peerId) throw ProtocolException("unknown token")
            if (batch.status != Wire.OFFER_ACCEPTED || batch.closed) throw ProtocolException("not accepted")
            val item = batch.offer.items.firstOrNull { it.relPath == relPath }
                ?: throw ProtocolException("not in offer: $relPath")
            if (item.size != size) throw ProtocolException("size mismatch: $relPath")
            validateRelPath(relPath)
            return when (val r = targets.create(peerName.safePeerDirName(), relPath)) {
                is SinkResult.Ready -> r.sink
                is SinkResult.Unavailable -> throw ProtocolException("Save location unavailable: ${r.reason}")
            }
        }

        override fun onPutProgress(token: String, relPath: String, done: Long, size: Long): Boolean {
            val batch = lock.withLock { batches[token] } ?: return false
            if (batch.closed) return false // cancelled: FileServer aborts receiving
            batch.progress[relPath] = done
            // called every 256KB, so throttle list/notification updates and watchdog resets
            // (the watchdog is 90 s, so 200ms throttling is harmless; end of file always passes)
            if (batch.throttle.pass(done, size)) {
                touch(batch)
                transfers.receiveProgress(batch.transferId, batch.progress.values.sum(), batch.guard)
            }
            return true
        }

        override fun onPutDone(token: String, relPath: String, savedPath: String) {
            val batch = lock.withLock { batches[token] } ?: return
            batch.progress[relPath] = batch.offer.items.first { it.relPath == relPath }.size
            batch.done += relPath
            batch.lastSaved = savedPath
            transfers.notifySaved(savedPath)
            if (batch.done.size >= batch.offer.count) {
                finish(batch, success = true)
            } else {
                touch(batch)
                transfers.receiveProgress(batch.transferId, batch.progress.values.sum(), batch.guard)
            }
        }

        override fun onPutFailed(token: String, relPath: String, reason: String) {
            val batch = lock.withLock { batches[token] } ?: return
            if (batch.closed) return
            FsLog.w(TAG, "put failed ${relPath}: $reason (resumes next time)")
            // Don't end on one file's failure (a resend resumes). Leave it to the watchdog
            touch(batch)
        }
    }

    // ---- Internal ----

    /** Queues [text] for the foreground UI to copy (App reads [textsToCopy]). */
    private fun leaveForUi(text: ReceivedText, auto: Boolean) {
        _textsToCopy.update { it + text }
        notifier.onTextAccepted(text)
        if (auto) notifier.onTextAutoAccepted(text)
    }

    /**
     * Writes one accepted text with [clipboard]. Retries a few times (the Windows clipboard is briefly
     * locked while another program has it open), then leaves it for the UI.
     */
    private suspend fun copyToClipboard(clipboard: TextClipboard, req: CopyRequest) {
        val text = req.text
        var lastError: Throwable? = null
        for (attempt in 1..COPY_ATTEMPTS) {
            // only the write is retried; the announcements below run once, outside the try
            val written = try {
                clipboard.setText(text.text)
                true
            } catch (e: Exception) {
                lastError = e
                FsLog.w(TAG, "clipboard: write failed (attempt $attempt/$COPY_ATTEMPTS): $e")
                false
            }
            if (written) {
                FsLog.i(TAG, "clipboard: copied ${text.text.length} chars from ${text.peerName} (${if (req.auto) "auto" else "manual"}, attempt $attempt)")
                _textCopied.tryEmit(text)
                notifier.onTextCopied(text, req.auto)
                return
            }
            if (attempt < COPY_ATTEMPTS) delay(COPY_RETRY_DELAY_MS)
        }
        FsLog.w(TAG, "clipboard: giving up after $COPY_ATTEMPTS attempts ($lastError); the window copies it when it is in front")
        leaveForUi(text, req.auto)
    }

    /** Activity: reset the watchdog. */
    private fun touch(batch: Batch) {
        batch.watchdog?.cancel()
        batch.watchdog = scope.launch {
            delay(IDLE_TIMEOUT_MS)
            if (!batch.closed && batch.done.size < batch.offer.count) {
                FsLog.w(TAG, "receive from ${batch.offer.peerName} idle for ${IDLE_TIMEOUT_MS / 1000}s; closing")
                transfers.receiveFailed(batch.transferId, "Interrupted. Send again to resume where it stopped.")
                finish(batch, success = false, report = false)
            }
        }
    }

    private fun finish(batch: Batch, success: Boolean, report: Boolean = true) {
        val first = lock.withLock {
            if (batch.closed) {
                false
            } else {
                batch.closed = true
                if (batch.offer.isTextOnly) {
                    // Keep for a while so the sender can read ACCEPTED via OFFER_STATUS, then remove
                    scope.launch {
                        delay(Consent.DECISION_KEEP_MS)
                        lock.withLock { batches.remove(batch.offer.token) }
                    }
                } else {
                    batches.remove(batch.offer.token)
                }
                true
            }
        }
        if (!first) return
        batch.watchdog?.cancel()
        if (report) {
            if (success) transfers.receiveFinished(batch.transferId, batch.lastSaved)
            else transfers.receiveFailed(batch.transferId, "Failed")
        }
        batch.guard?.end(success)
        FsLog.i(TAG, "receive from ${batch.offer.peerName} ${if (success) "completed" else "closed"}")
    }

    private fun cancelBatch(token: String) {
        val batch = lock.withLock { batches[token] } ?: return
        FsLog.i(TAG, "receive from ${batch.offer.peerName} cancelled by user")
        transfers.receiveCancelled(batch.transferId)
        finish(batch, success = false, report = false)
        // Later PUTs are rejected as unknown token -> the sender stops with an error
    }

    private fun validateRelPath(relPath: String) {
        val parts = relPath.split('/').filter { it.isNotEmpty() }
        if (parts.isEmpty()) throw ProtocolException("invalid path")
        if (parts.any { it == ".." || it == "." || it.contains('\\') || it.contains('\u0000') }) {
            throw ProtocolException("invalid path")
        }
    }

    companion object {
        const val IDLE_TIMEOUT_MS = 90_000L
        /** Clipboard write attempts before leaving the text for the UI. */
        const val COPY_ATTEMPTS = 5
        const val COPY_RETRY_DELAY_MS = 200L
    }
}
