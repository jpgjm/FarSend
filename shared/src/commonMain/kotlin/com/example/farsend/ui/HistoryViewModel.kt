package com.example.farsend.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.farsend.AppGraph
import com.example.farsend.AppInfo
import com.example.farsend.data.PairingLogEntry
import com.example.farsend.data.TransferItem
import com.example.farsend.data.TransferState
import com.example.farsend.log.FsLog
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn

private const val TAG = "${AppInfo.NAME}/HistoryVM"

/** The history screen: transfers (newest first, as kept by Transfers) and the pairing log. */
data class HistoryUiState(
    val transfers: List<TransferItem> = emptyList(),
    val pairingLog: List<PairingLogEntry> = emptyList(),
) {
    /** "Clear all" on the Transfers tab keeps running rows, so it needs a finished one. */
    val canClearTransfers: Boolean get() = transfers.any { it.state != TransferState.Running }
    val canClearPairing: Boolean get() = pairingLog.isNotEmpty()
}

class HistoryViewModel(private val graph: AppGraph) : ViewModel() {
    val uiState: StateFlow<HistoryUiState> =
        combine(graph.transfers.items, graph.pairing.history.entries, ::HistoryUiState)
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), HistoryUiState())

    fun cancel(id: Int) {
        FsLog.d(TAG, "cancel #$id")
        graph.transfers.cancel(id)
    }

    fun clearTransfers() {
        FsLog.i(TAG, "clear transfer history (${uiState.value.transfers.size} rows)")
        graph.transfers.clearFinished()
    }

    fun clearPairing() {
        FsLog.i(TAG, "clear pairing history (${uiState.value.pairingLog.size} rows)")
        graph.pairing.history.clear()
    }
}
