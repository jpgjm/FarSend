package com.example.farsend.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import com.example.farsend.AppGraph
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.compose.ui.unit.dp
import com.example.farsend.data.IncomingOffer
import com.example.farsend.data.PairingRequest
import com.example.farsend.data.UnpairNotice
import com.example.farsend.text.FsText
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.HorizontalDivider
import androidx.compose.ui.layout.layout
import com.example.farsend.log.FsLog
import com.example.farsend.AppInfo

private const val TAG = "${AppInfo.NAME}/App"

/**
 * The app: screens ([AppNavigation]), the app-wide snackbar and the consent dialogs.
 * The theme (MaterialTheme) is applied by each platform's entry point
 * (dynamic color on Android, default M3 colors on desktop and iOS).
 */
@Composable
fun App(graph: AppGraph, hooks: UiHooks) {
    // app-wide snackbar (with ×, Short). Screens call LocalSnackbar.current.show(...)
    val snackbarHost = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarController(snackbarHost, scope) }
    // show the snackbar above the anchor's top (like setAnchorView) so it doesn't cover the
    // navigation bar, FAB or system navigation bar. Screens without an anchor use the system bar.
    val anchors = remember { SnackbarAnchors() }
    var rootBottomPx by remember { mutableFloatStateOf(0f) }
    val density = LocalDensity.current
    CompositionLocalProvider(LocalSnackbar provides snackbar, LocalSnackbarAnchors provides anchors) {
        Box(Modifier.fillMaxSize().onGloballyPositioned { rootBottomPx = it.boundsInWindow().bottom }) {
            AppContent(graph, hooks)
            val anchorTop = anchors.topPx
            val hostModifier = if (anchorTop != null && rootBottomPx > anchorTop) {
                Modifier.padding(bottom = with(density) { (rootBottomPx - anchorTop).toDp() } + 8.dp)
            } else {
                Modifier.windowInsetsPadding(WindowInsets.navigationBars)
            }
            SnackbarHost(snackbarHost, Modifier.align(Alignment.BottomCenter).then(hostModifier))
        }
    }
}

@Composable
private fun AppContent(graph: AppGraph, hooks: UiHooks) {
    val viewModel = viewModel { AppViewModel(graph) }
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val backStack = rememberAppBackStack()
    val snackbar = LocalSnackbar.current
    val clipboard = LocalClipboard.current

    // copy accepted text the data layer left for the UI (iOS, or when writing the clipboard directly failed).
    // Runs only while the UI is STARTED, so text accepted meanwhile is copied when the window/app comes back.
    val textToCopy = state.textToCopy
    LaunchedEffect(textToCopy?.token) {
        val t = textToCopy ?: return@LaunchedEffect
        val error = runCatching { clipboard.writePlainText(t.text) }.exceptionOrNull()
        viewModel.textCopied(t.token, t.text.length, error)
        snackbar.show(if (error == null) FsText.copiedToClipboard else FsText.copyFailed)
    }

    // messages from background work: receiving started ("Show"), results of our pairing requests
    val message = state.message
    LaunchedEffect(message?.id) {
        val m = message ?: return@LaunchedEffect
        viewModel.messageShown(m.id)
        when (val action = m.action) {
            null -> snackbar.show(m.text)
            MessageAction.OpenHistory -> snackbar.reportTransferStarted(m.text) { backStack.open(HistoryKey) }
            is MessageAction.ReRequest -> snackbar.showWithAction(m.text, FsText.reRequest, indefinite = m.indefinite) {
                viewModel.requestPairingAgain(action.peer)
            }
        }
    }

    AppNavigation(graph, hooks, backStack)

    state.offer?.let { offer ->
        IncomingOfferDialog(
            offer = offer,
            onAccept = { viewModel.decideOffer(offer.token, accept = true) },
            onReject = { viewModel.decideOffer(offer.token, accept = false) },
        )
    }

    state.pairRequest?.let { req ->
        PairingRequestDialog(
            request = req,
            onAccept = { viewModel.decidePairing(req.token, accept = true) },
            onReject = { viewModel.decidePairing(req.token, accept = false) },
        )
    }

    // null while a pairing request is up (never two dialogs at once)
    state.unpairNotice?.let { notice ->
        UnpairedDialog(notice = notice, onOk = { viewModel.dismissUnpairNotice(notice.peerId) })
    }
}

/**
 * Pairing request dialog. "Allow" adds the other device to this device's allow list.
 * Outside taps and back don't close it (choose "Allow" or "Cancel"; auto-cancelled after 120 s).
 */
@Composable
private fun PairingRequestDialog(request: PairingRequest, onAccept: () -> Unit, onReject: () -> Unit) {
    ConfirmDialog(
        title = FsText.pairRequestTitle,
        text = FsText.pairRequestBody(request.peerName, request.shortId),
        confirmLabel = FsText.allow,
        onConfirm = onAccept,
        onDismiss = onReject,
        dismissOnOutside = false,
    )
}

/**
 * Notice that the other device unpaired (already removed from this device). OK button only.
 * Outside taps and back don't close it (OK does).
 */
@Composable
private fun UnpairedDialog(notice: UnpairNotice, onOk: () -> Unit) {
    ConfirmDialog(
        title = FsText.unpairedTitle,
        text = FsText.unpairedBody(notice.peerName, notice.shortId),
        confirmLabel = "OK",
        onConfirm = onOk,
        onDismiss = onOk,
        dismissLabel = null,
        dismissOnOutside = false,
    )
}

/**
 * "Accept / Decline" consent dialog (matches QSProbe's consent sheet).
 * Text-only offers show the text with "Copy / Close" (like LocalSend; Copy = accept).
 */
@Composable
private fun IncomingOfferDialog(offer: IncomingOffer, onAccept: () -> Unit, onReject: () -> Unit) {
    val textOnly = offer.isTextOnly
    AlertDialog(
        onDismissRequest = { /* outside taps don't close it (a decision is needed) */ },
        title = { Text(FsText.offerTitle(offer.peerName, textOnly)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (offer.items.isNotEmpty()) {
                    Text(FsText.offerFilesQuestion(offer.count, offer.totalBytes))
                    // Every item, scrollable (like Hail's list dialog). The question above, the timeout
                    // note and the buttons stay fixed; weight(fill = false) gives the list only the
                    // height left over, so short lists don't stretch the dialog.
                    OfferItemList(offer, Modifier.weight(1f, fill = false))
                }
                if (offer.texts.isNotEmpty()) {
                    val chars = offer.texts.sumOf { it.length }
                    Text(
                        if (textOnly) FsText.offerTextQuestion(chars)
                        else "Also includes text ($chars ${if (chars == 1) "character" else "characters"}, copied to the clipboard).",
                    )
                    Card(Modifier.fillMaxWidth().heightIn(max = 240.dp)) {
                        SelectionContainer {
                            Text(
                                offer.texts.joinToString("\n\n"),
                                Modifier.verticalScroll(rememberScrollState()).padding(10.dp),
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                }
                Text("Declined automatically if you don't respond within ${FsText.consentTimeoutSeconds} seconds.", style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = { TextButton(onClick = onAccept) { Text(FsText.offerAcceptLabel(textOnly)) } },
        dismissButton = { TextButton(onClick = onReject) { Text(FsText.offerRejectLabel(textOnly)) } },
    )
}

/** AlertDialog's horizontal content padding (M3 DialogPadding), used to run the dividers edge to edge. */
private val DialogSidePadding = 24.dp

/**
 * File list of an incoming offer. Shows every item and scrolls; a full-width divider appears above /
 * below the list only while items are hidden on that side (same look as Hail's working-mode dialog).
 */
@Composable
private fun OfferItemList(offer: IncomingOffer, modifier: Modifier = Modifier) {
    // Keyed by token: a new offer starts at the top instead of keeping the previous scroll position.
    val listState = remember(offer.token) { LazyListState() }
    LaunchedEffect(offer.token) {
        FsLog.d(TAG, "offer dialog: listing ${offer.items.size} items from ${offer.peerName}")
    }
    Column(modifier) {
        if (listState.canScrollBackward) HorizontalDivider(Modifier.dialogFullWidth())
        LazyColumn(
            state = listState,
            modifier = Modifier.weight(1f, fill = false),
            verticalArrangement = Arrangement.spacedBy(4.dp),
            contentPadding = PaddingValues(vertical = 4.dp),
        ) {
            items(offer.items) {
                Text("• ${it.relPath} · ${sizeText(it.size)}", style = MaterialTheme.typography.bodySmall)
            }
        }
        if (listState.canScrollForward) HorizontalDivider(Modifier.dialogFullWidth())
    }
}

/** Widens a child past the dialog's side padding so it spans the whole dialog. */
private fun Modifier.dialogFullWidth(): Modifier = layout { measurable, constraints ->
    val extra = DialogSidePadding.roundToPx() * 2
    val width = constraints.maxWidth + extra
    val placeable = measurable.measure(constraints.copy(minWidth = width, maxWidth = width))
    layout(constraints.maxWidth, placeable.height) { placeable.place(-extra / 2, 0) }
}
