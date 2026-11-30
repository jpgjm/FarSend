package com.example.farsend.data

import com.example.farsend.net.IrohNode
import com.example.farsend.proto.DownloadTargets
import com.example.farsend.proto.SinkResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.Collections
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Received text with "Accept without asking" ON: written by TextClipboard right away (no UI needed,
 * so it works with the window minimized), and left for the UI only when writing keeps failing.
 */
class IncomingClipboardTest {
    private class MemStore : KeyValueStore {
        val map = HashMap<String, String>()
        override fun getString(key: String) = map[key]
        override fun putString(key: String, value: String?) { if (value == null) map.remove(key) else map[key] = value }
        override fun getBoolean(key: String, default: Boolean) = map[key]?.toBoolean() ?: default
        override fun putBoolean(key: String, value: Boolean) { map[key] = value.toString() }
    }

    private class RecordingNotifier : IncomingNotifier {
        val copied = Collections.synchronizedList(mutableListOf<Pair<String, Boolean>>())
        val leftForUi = Collections.synchronizedList(mutableListOf<String>())
        val autoLeftForUi = Collections.synchronizedList(mutableListOf<String>())
        override fun onTextCopied(text: ReceivedText, auto: Boolean) { copied += text.text to auto }
        override fun onTextAccepted(text: ReceivedText) { leftForUi += text.text }
        override fun onTextAutoAccepted(text: ReceivedText) { autoLeftForUi += text.text }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @AfterTest fun tearDown() = scope.cancel()

    private fun incoming(clipboard: TextClipboard?, autoAccept: Boolean = true): Incoming {
        val store = MemStore().apply {
            map["secretKey"] = java.util.Base64.getEncoder().encodeToString(ByteArray(32) { it.toByte() })
        }
        val settings = Settings(store, "Test-PC").apply { setAutoAcceptIncoming(autoAccept) }
        val transfers = Transfers(IrohNode(settings, scope), scope)
        val targets = object : DownloadTargets {
            override fun create(peerName: String, remotePath: String): SinkResult = error("not used")
        }
        return Incoming(settings, targets, transfers, scope, clipboard = clipboard)
    }

    @Test
    fun autoAcceptedTextIsWrittenWithoutTheUi() = runBlocking {
        val written = Collections.synchronizedList(mutableListOf<String>())
        val incoming = incoming(TextClipboard { written += it })
        val notifier = RecordingNotifier().also { incoming.notifier = it }
        // subscribe before the offer: textCopied has no replay
        val copiedEvent = async(start = CoroutineStart.UNDISPATCHED) { incoming.textCopied.first() }

        incoming.handlerFor("peer-a").offer(emptyList(), listOf("Röbin", "Canción"))

        withTimeout(5_000) { assertEquals("Röbin", copiedEvent.await().text) }
        withTimeout(5_000) { while (written.size < 2) kotlinx.coroutines.delay(10) }
        assertEquals(listOf("Röbin", "Canción"), written.toList()) // in the order received
        assertEquals(listOf("Röbin" to true, "Canción" to true), notifier.copied.toList())
        assertTrue(incoming.textsToCopy.value.isEmpty(), "nothing left for the UI")
        assertTrue(notifier.leftForUi.isEmpty())
        assertTrue(notifier.autoLeftForUi.isEmpty())
    }

    @Test
    fun manuallyAcceptedTextIsWrittenToo() = runBlocking {
        val written = Collections.synchronizedList(mutableListOf<String>())
        val incoming = incoming(TextClipboard { written += it }, autoAccept = false)
        val notifier = RecordingNotifier().also { incoming.notifier = it }

        val r = incoming.handlerFor("peer-a").offer(emptyList(), listOf("hello"))
        incoming.decide(r.token, accept = true)

        withTimeout(5_000) { while (notifier.copied.isEmpty()) kotlinx.coroutines.delay(10) }
        assertEquals(listOf("hello"), written.toList())
        assertEquals(listOf("hello" to false), notifier.copied.toList())
    }

    @Test
    fun busyClipboardIsRetried() = runBlocking {
        var calls = 0
        val written = Collections.synchronizedList(mutableListOf<String>())
        val incoming = incoming(TextClipboard {
            calls++
            if (calls < 3) throw IllegalStateException("cannot open system clipboard")
            written += it
        })
        val notifier = RecordingNotifier().also { incoming.notifier = it }

        incoming.handlerFor("peer-a").offer(emptyList(), listOf("hi"))

        withTimeout(5_000) { while (notifier.copied.isEmpty()) kotlinx.coroutines.delay(10) }
        assertEquals(3, calls)
        assertEquals(listOf("hi"), written.toList())
        assertTrue(incoming.textsToCopy.value.isEmpty())
    }

    @Test
    fun textIsLeftForTheUiWhenWritingKeepsFailing() = runBlocking {
        val incoming = incoming(TextClipboard { throw IllegalStateException("cannot open system clipboard") })
        val notifier = RecordingNotifier().also { incoming.notifier = it }

        incoming.handlerFor("peer-a").offer(emptyList(), listOf("hi"))

        val queued = withTimeout(5_000) { incoming.textsToCopy.first { it.isNotEmpty() } }
        assertEquals(listOf("hi"), queued.map { it.text })
        assertEquals(listOf("hi"), notifier.leftForUi.toList())
        assertEquals(listOf("hi"), notifier.autoLeftForUi.toList())
        assertTrue(notifier.copied.isEmpty())
    }

    @Test
    fun withoutTextClipboardTheUiCopiesAsBefore() = runBlocking {
        val incoming = incoming(clipboard = null)
        val notifier = RecordingNotifier().also { incoming.notifier = it }

        incoming.handlerFor("peer-a").offer(emptyList(), listOf("hi"))

        assertEquals(listOf("hi"), incoming.textsToCopy.value.map { it.text })
        assertEquals(listOf("hi"), notifier.leftForUi.toList())
        assertEquals(listOf("hi"), notifier.autoLeftForUi.toList())
    }

    @Test
    fun failingNotifierNeitherRewritesNorStopsLaterCopies() = runBlocking {
        val written = Collections.synchronizedList(mutableListOf<String>())
        val incoming = incoming(TextClipboard { written += it })
        incoming.notifier = object : IncomingNotifier {
            override fun onTextCopied(text: ReceivedText, auto: Boolean) = error("notification failed")
        }

        incoming.handlerFor("peer-a").offer(emptyList(), listOf("one"))
        incoming.handlerFor("peer-b").offer(emptyList(), listOf("two"))

        withTimeout(5_000) { while (written.size < 2) kotlinx.coroutines.delay(10) }
        kotlinx.coroutines.delay(500) // a retry would add more writes
        assertEquals(listOf("one", "two"), written.toList())
    }
}
