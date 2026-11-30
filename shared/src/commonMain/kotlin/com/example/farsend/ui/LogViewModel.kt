package com.example.farsend.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.farsend.log.FsLog
import com.example.farsend.log.LogEntry
import com.example.farsend.log.LogLevel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn

/** The log screen: entries at or above the chosen level. */
data class LogUiState(
    val minLevel: LogLevel = LogLevel.DEBUG,
    val entries: List<LogEntry> = emptyList(),
)

class LogViewModel : ViewModel() {
    private val minLevel = MutableStateFlow(LogLevel.DEBUG)

    val uiState: StateFlow<LogUiState> = combine(minLevel, FsLog.entries) { level, all ->
        LogUiState(level, all.filter { it.level.ordinal >= level.ordinal })
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), LogUiState())

    fun setMinLevel(level: LogLevel) {
        minLevel.value = level
    }

    /** The visible lines as text (for "Copy"). */
    fun snapshot(): String = FsLog.snapshot(minLevel.value)

    fun clear() = FsLog.clear()
}
