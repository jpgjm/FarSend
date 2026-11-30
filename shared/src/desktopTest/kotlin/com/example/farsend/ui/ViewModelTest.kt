package com.example.farsend.ui

import com.example.farsend.AppGraph
import com.example.farsend.data.Incoming
import com.example.farsend.data.KeyValueStore
import com.example.farsend.data.Pairing
import com.example.farsend.data.Peer
import com.example.farsend.data.Settings
import com.example.farsend.data.Transfers
import com.example.farsend.log.FsLog
import com.example.farsend.log.LogLevel
import com.example.farsend.net.IrohNode
import com.example.farsend.proto.DownloadTargets
import com.example.farsend.proto.SinkResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The screen ViewModels: one uiState built from the data layer, actions go back to it. */
@OptIn(ExperimentalCoroutinesApi::class)
class ViewModelTest {
    private class MemStore : KeyValueStore {
        val map = HashMap<String, String>()
        override fun getString(key: String) = map[key]
        override fun putString(key: String, value: String?) { if (value == null) map.remove(key) else map[key] = value }
        override fun getBoolean(key: String, default: Boolean) = map[key]?.toBoolean() ?: default
        override fun putBoolean(key: String, value: Boolean) { map[key] = value.toString() }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @BeforeTest fun setUp() = Dispatchers.setMain(Dispatchers.Unconfined)

    @AfterTest fun tearDown() {
        scope.cancel()
        Dispatchers.resetMain()
    }

    private fun graph(): AppGraph {
        val store = MemStore().apply {
            map["secretKey"] = java.util.Base64.getEncoder().encodeToString(ByteArray(32) { it.toByte() })
        }
        val settings = Settings(store, "Test-PC")
        val node = IrohNode(settings, scope)
        val transfers = Transfers(node, scope)
        val targets = object : DownloadTargets {
            override fun create(peerName: String, remotePath: String): SinkResult = error("not used")
        }
        return AppGraph(settings, node, transfers, Incoming(settings, targets, transfers, scope), Pairing(settings, node, scope))
    }

    /** Collects uiState in the background (WhileSubscribed only updates while someone collects). */
    private fun <T> CoroutineScope.subscribe(flow: kotlinx.coroutines.flow.Flow<T>) = launch { flow.collect { } }

    @Test
    fun homeStateFollowsSettings() = runBlocking {
        val g = graph()
        val vm = HomeViewModel(g)
        val job = subscribe(vm.uiState)
        assertEquals("Test-PC", vm.uiState.first { it.endpointId.isNotEmpty() }.deviceName)

        vm.setDeviceName("Desk")
        assertEquals("Desk", vm.uiState.first { it.customName == "Desk" }.deviceName)
        vm.setDeviceName("")
        assertEquals("Test-PC", vm.uiState.first { it.customName.isEmpty() }.deviceName)

        vm.setAutoAccept(true)
        assertTrue(vm.uiState.first { it.autoAccept }.autoAccept)
        assertTrue(g.settings.autoAcceptIncoming.value)
        job.cancel()
    }

    @Test
    fun addingAnUnpairedPeerOnlyRequestsAndSaysSo() = runBlocking {
        val g = graph()
        val vm = HomeViewModel(g)
        val job = subscribe(vm.uiState)
        vm.addPeer(Peer("c".repeat(52), "Phone"))
        val msg = vm.uiState.first { it.message != null }.message!!
        assertTrue(msg.text.startsWith("Pairing request sent"))
        assertFalse(g.settings.isPaired("c".repeat(52)), "adding only sends a request")
        vm.messageShown(msg.id)
        assertNull(vm.uiState.first { it.message == null }.message)
        job.cancel()
    }

    @Test
    fun relayIsUsableOnlyWhenTheNodeUsesIt() {
        assertFalse(relayUsable("", IrohNode.Status.Online("https://r.example/")))
        assertTrue(relayUsable("https://R.example", IrohNode.Status.Online("https://r.example./")))
        assertFalse(relayUsable("https://r.example", IrohNode.Status.Online("https://other.example")))
        assertFalse(relayUsable("https://r.example", IrohNode.Status.Starting))
    }

    @Test
    fun historyClearNeedsAFinishedRow() = runBlocking {
        val vm = HistoryViewModel(graph())
        val job = subscribe(vm.uiState)
        val s = vm.uiState.value
        assertFalse(s.canClearTransfers)
        assertFalse(s.canClearPairing)
        job.cancel()
    }

    @Test
    fun logFiltersByLevel() = runBlocking {
        FsLog.clear()
        FsLog.d("T", "debug line")
        FsLog.w("T", "warn line")
        val vm = LogViewModel()
        val job = subscribe(vm.uiState)
        assertEquals(2, vm.uiState.first { it.entries.size == 2 }.entries.size)
        vm.setMinLevel(LogLevel.WARN)
        val warnOnly = vm.uiState.first { it.minLevel == LogLevel.WARN }
        assertEquals(1, warnOnly.entries.size)
        assertTrue(warnOnly.entries.single().line.contains("warn line"))
        job.cancel()
    }

    @Test
    fun appStateStartsWithNothingToShow() = runBlocking {
        val vm = AppViewModel(graph())
        val job = subscribe(vm.uiState)
        val s = vm.uiState.value
        assertNull(s.offer)
        assertNull(s.pairRequest)
        assertNull(s.unpairNotice)
        assertNull(s.message)
        job.cancel()
    }
}
