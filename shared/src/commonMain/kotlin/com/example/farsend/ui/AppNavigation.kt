package com.example.farsend.ui

import androidx.compose.runtime.Composable
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.navigation3.rememberViewModelStoreNavEntryDecorator
import androidx.navigation3.runtime.NavBackStack
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.runtime.rememberNavBackStack
import androidx.navigation3.runtime.rememberSaveableStateHolderNavEntryDecorator
import androidx.navigation3.ui.NavDisplay
import androidx.savedstate.serialization.SavedStateConfiguration
import com.example.farsend.AppGraph
import com.example.farsend.AppInfo
import com.example.farsend.log.FsLog
import kotlinx.serialization.Serializable
import kotlinx.serialization.modules.SerializersModule
import kotlinx.serialization.modules.polymorphic
import kotlinx.serialization.modules.subclass

private const val TAG = "${AppInfo.NAME}/Nav"

/** Destinations. The home screen (Device Hub / Settings tabs) is the start. */
@Serializable
data object HomeKey : NavKey

/** History (Transfers | Pairing). */
@Serializable
data object HistoryKey : NavKey

/** In-app log. */
@Serializable
data object LogsKey : NavKey

/**
 * The back stack survives process death on Android (saved state). Outside the JVM, saving a
 * NavKey needs its serializer registered here (there is no reflection).
 */
private val navConfig = SavedStateConfiguration {
    serializersModule = SerializersModule {
        polymorphic(NavKey::class) {
            subclass(HomeKey::class)
            subclass(HistoryKey::class)
            subclass(LogsKey::class)
        }
    }
}

@Composable
fun rememberAppBackStack(): NavBackStack<NavKey> = rememberNavBackStack(navConfig, HomeKey)

/** Opens [key] unless it is already on top (repeated taps and snackbar "Show" don't stack it twice). */
fun NavBackStack<NavKey>.open(key: NavKey) {
    if (lastOrNull() == key) return
    FsLog.d(TAG, "open $key")
    add(key)
}

/**
 * Screens. Back (Android back, iOS edge swipe, Esc on desktop) pops through NavDisplay, so the
 * screens don't handle it themselves. Each entry gets its own ViewModelStore: a screen's
 * ViewModel is cleared when the screen leaves the back stack.
 */
@Composable
internal fun AppNavigation(graph: AppGraph, hooks: UiHooks, backStack: NavBackStack<NavKey>) {
    val back: () -> Unit = {
        if (backStack.size > 1) {
            FsLog.d(TAG, "back from ${backStack.last()}")
            backStack.removeAt(backStack.lastIndex)
        }
    }
    NavDisplay(
        backStack = backStack,
        onBack = back,
        entryDecorators = listOf(
            rememberSaveableStateHolderNavEntryDecorator(),
            rememberViewModelStoreNavEntryDecorator(),
        ),
        entryProvider = entryProvider {
            entry<HomeKey> {
                HomeScreen(
                    viewModel = viewModel { HomeViewModel(graph) },
                    hooks = hooks,
                    onOpenLogs = { backStack.open(LogsKey) },
                    onOpenTransfers = { backStack.open(HistoryKey) },
                )
            }
            entry<HistoryKey> {
                HistoryScreen(viewModel = viewModel { HistoryViewModel(graph) }, onBack = back)
            }
            entry<LogsKey> {
                LogScreen(viewModel = viewModel { LogViewModel() }, onBack = back)
            }
        },
    )
}
