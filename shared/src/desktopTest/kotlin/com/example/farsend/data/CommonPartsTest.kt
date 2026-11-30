package com.example.farsend.data

import com.example.farsend.proto.FileNames
import com.example.farsend.proto.Wire
import com.example.farsend.text.FsText
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Behaviour of parts shared (numbering, progress throttling, awaiting a decision, settings, replacing stale tokens). */
class CommonPartsTest {
    private class MemStore : KeyValueStore {
        val map = HashMap<String, String>()
        override fun getString(key: String) = map[key]
        override fun putString(key: String, value: String?) { if (value == null) map.remove(key) else map[key] = value }
        override fun getBoolean(key: String, default: Boolean) = map[key]?.toBoolean() ?: default
        override fun putBoolean(key: String, value: Boolean) { map[key] = value.toString() }
    }

    @Test
    fun numberedNames() {
        assertEquals("a (1).txt", FileNames.numbered("a.txt", 1))
        assertEquals("a.tar (2).gz", FileNames.numbered("a.tar.gz", 2))
        assertEquals("README (1)", FileNames.numbered("README", 1))
        // dot-files keep the leading dot (a naive extension split would produce " (1).bashrc")
        assertEquals(".bashrc (1)", FileNames.numbered(".bashrc", 1))
        val used = setOf("a.txt", "a (1).txt")
        assertEquals("a (2).txt", FileNames.firstFree("a.txt") { it in used })
        assertEquals("b.txt", FileNames.firstFree("b.txt") { it in used })
    }

    @Test
    fun progressThrottleLetsLastThrough() {
        val t = ProgressThrottle(intervalMs = 60_000)
        assertTrue(t.pass(1, 100))   // the first one passes
        assertFalse(t.pass(2, 100))  // throttled within the interval
        assertFalse(t.pass(99, 100))
        assertTrue(t.pass(100, 100)) // the final one always passes
    }

    @Test
    fun awaitDecisionPollsUntilDecided() = runBlocking {
        assertEquals(5, Consent.awaitDecision(5, { it < 5 }) { error("not called") })
        var calls = 0
        val r = Consent.awaitDecision(0, { it == 0 }) { calls++; if (calls < 2) 0 else 7 }
        assertEquals(7, r)
        assertEquals(2, calls)
        assertEquals(24, Consent.newToken().length)
        assertEquals("a_b_c", "a/b:c".safePeerDirName())
        assertEquals("peer", "  ".safePeerDirName())
    }

    @Test
    fun boolSettingsKeepKeysAndDefaults() {
        val store = MemStore()
        val s1 = Settings(store, defaultDeviceName = "me")
        // "Always listen" and "Keep screen on" start off on every platform
        assertFalse(s1.alwaysListen.value)
        assertFalse(s1.keepScreenOn.value)
        assertFalse(s1.keepAliveAudio.value)
        assertFalse(s1.autoAcceptIncoming.value)
        assertEquals(Settings.SAVE_DEST_APP, s1.saveDestKind.value)
        s1.setAlwaysListen(true)
        s1.setAlwaysListen(false)
        s1.setAutoAcceptIncoming(true)
        s1.setSaveDestToken("/tmp/custom")
        s1.setSaveDestKind(Settings.SAVE_DEST_CUSTOM)
        assertFalse(s1.alwaysListen.value)
        // survives re-creation (the storage keys are stable)
        val s2 = Settings(store, defaultDeviceName = "me")
        assertFalse(s2.alwaysListen.value)
        assertTrue(s2.autoAcceptIncoming.value)
        assertEquals(Settings.SAVE_DEST_CUSTOM, s2.saveDestKind.value)
        assertEquals("/tmp/custom", s2.saveDestToken.value)
    }

    @Test
    fun unreadableSettingsAreKeptNotOverwritten() {
        val store = MemStore()
        store.map["peers"] = "{not json"
        store.map["secretKey"] = "c2hvcnQ=" // valid base64 but 5 bytes, not a 32-byte key
        store.map["unpairedByMe"] = "[1,"
        val s = Settings(store, defaultDeviceName = "me")
        // starts empty with a new key...
        assertTrue(s.peers.value.isEmpty())
        assertEquals(64, s.endpointId.length)
        // ...but the unreadable values are kept next to the keys, so nothing is lost silently
        assertEquals("{not json", store.map["peers$CORRUPT_SUFFIX"])
        assertEquals("c2hvcnQ=", store.map["secretKey$CORRUPT_SUFFIX"])
        assertEquals("[1,", store.map["unpairedByMe$CORRUPT_SUFFIX"])
        // saving again overwrites only the live key, not the kept copy
        s.addPeer(Peer("a".repeat(64), "A"))
        assertEquals("{not json", store.map["peers$CORRUPT_SUFFIX"])
        // a readable store keeps its key across restarts (no backup made)
        val again = Settings(store, defaultDeviceName = "me")
        assertEquals(s.endpointId, again.endpointId)
        assertEquals(listOf("A"), again.peers.value.map { it.name })
    }

    /** Fake platform folders: "ok" tokens are usable, anything else is gone. */
    private class FakeFolders : SaveFolderAccess {
        val replaced = mutableListOf<Pair<String?, String>>()
        override val defaultPath = "/default"
        override val defaultLabel = "Default (Fake)"
        // Targets that only report which folder they are (no file is written)
        private fun marker(name: String) = object : com.example.farsend.proto.DownloadTargets {
            override fun create(peerName: String, remotePath: String) = com.example.farsend.proto.SinkResult.Unavailable(name)
        }
        override fun defaultTargets(): com.example.farsend.proto.DownloadTargets = marker("default")
        override fun customPath(token: String): String? = if (token.startsWith("ok")) "/custom/$token" else null
        override fun customName(token: String) = token
        override fun customTargets(token: String): com.example.farsend.proto.DownloadTargets? =
            if (token.startsWith("ok")) marker("custom $token") else null
        override fun onCustomReplaced(oldToken: String?, newToken: String) { replaced += oldToken to newToken }
    }

    @Test
    fun saveDestControllerPicksTheFolderAndNeverFallsBackSilently() {
        val settings = Settings(MemStore(), defaultDeviceName = "me")
        val folders = FakeFolders()
        val c = SaveDestController(settings, folders)
        assertEquals("Default (Fake)", c.state.value.defaultLabel)
        assertEquals("default", (c.create("p", "a.txt") as com.example.farsend.proto.SinkResult.Unavailable).reason)
        // Custom selected without a folder: refused with a reason, not saved to Default
        c.selectCustom()
        assertEquals(FsText.saveDestNotPicked, (c.create("p", "a.txt") as com.example.farsend.proto.SinkResult.Unavailable).reason)
        c.setCustomFolder("ok1")
        c.setCustomFolder("ok2")
        assertEquals(listOf<Pair<String?, String>>(null to "ok1", "ok1" to "ok2"), folders.replaced)
        assertEquals("/custom/ok2", c.state.value.customPath)
        assertEquals("custom ok2", (c.create("p", "a.txt") as com.example.farsend.proto.SinkResult.Unavailable).reason)
        // a folder that became unusable: refused with the "pick again" reason
        c.setCustomFolder("gone")
        assertEquals(null, c.state.value.customPath)
        assertEquals(FsText.saveDestUnusable("gone"), (c.create("p", "a.txt") as com.example.farsend.proto.SinkResult.Unavailable).reason)
    }

    @Test
    fun deviceNameDefaultsToModelAndPersists() {
        val store = MemStore()
        val s1 = Settings(store, defaultDeviceName = "F-51F")
        assertEquals("F-51F", s1.deviceName)
        s1.setDeviceName("  Living room  ")
        assertEquals("Living room", s1.deviceName)
        assertEquals("Living room", Settings(store, defaultDeviceName = "F-51F").deviceName)
        // blank goes back to the model name; long names are cut to the wire limit
        s1.setDeviceName(" ")
        assertEquals("F-51F", s1.deviceName)
        s1.setDeviceName("x".repeat(Wire.MAX_NAME_CHARS + 5))
        assertEquals(Wire.MAX_NAME_CHARS, s1.deviceName.length)
    }

    @Test
    fun renamePeerOnlyChangesPairedPeers() {
        val store = MemStore()
        val s = Settings(store, defaultDeviceName = "me")
        s.addPeer(Peer("a".repeat(64), "Old"))
        assertTrue(s.renamePeer("a".repeat(64), "New"))
        assertFalse(s.renamePeer("a".repeat(64), "New")) // unchanged
        assertFalse(s.renamePeer("a".repeat(64), "  ")) // blank is ignored
        assertFalse(s.renamePeer("b".repeat(64), "Other")) // not paired
        assertEquals(listOf("New"), Settings(store, defaultDeviceName = "me").peers.value.map { it.name })
    }

    @Test
    fun resetIdentityGivesNewIdAndClearsPairs() {
        val store = MemStore()
        val s = Settings(store, defaultDeviceName = "me")
        s.setDeviceName("Desk")
        s.setRelayUrl("https://relay.example.com")
        val oldId = s.endpointId
        s.addPeer(Peer("a".repeat(64), "A"))
        s.removePeer("a".repeat(64), byMe = true)
        s.addPeer(Peer("c".repeat(64), "C"))
        assertTrue(s.isUnpairedByMe("a".repeat(64)))
        s.resetIdentity()
        assertNotEquals(oldId, s.endpointId)
        assertEquals(s.endpointId, s.endpointIdFlow.value)
        assertTrue(s.peers.value.isEmpty())
        assertFalse(s.isUnpairedByMe("a".repeat(64)))
        // name and relay stay; the new key survives re-creation
        val again = Settings(store, defaultDeviceName = "me")
        assertEquals(s.endpointId, again.endpointId)
        assertEquals("Desk", again.deviceName)
        assertEquals("https://relay.example.com", again.relayUrl.value)
        assertTrue(again.peers.value.isEmpty())
    }
}
