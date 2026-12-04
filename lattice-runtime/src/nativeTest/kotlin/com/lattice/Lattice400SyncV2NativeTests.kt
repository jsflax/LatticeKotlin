package com.lattice

import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@Model(tableName = "native_v4_scoped_items")
class NativeScopedItem {
    @Unique
    var slug: String = ""
    var title: String = ""
    var score: Int = 0
}

@Model(tableName = "native_v4_scoped_leaves")
class NativeScopedLeaf {
    var label: String = ""
}

@Model(tableName = "native_v4_scoped_folders")
class NativeScopedFolder {
    var name: String = ""
    var items: LatticeList<NativeScopedLeaf> = LatticeList()
}

@Model(tableName = "native_v4_history_items")
class NativeHistoryItem {
    var note: String = ""
    var seq: Int = 0
}

private object WireV2TestCodec {
    const val MAGIC: Byte = 0x4C
    const val VERSION_PLAIN: Byte = 0x20
    const val OP_HELLO: Byte = 0x01
    const val OP_AUTH_REFRESH: Byte = 0x02
    const val OP_SUBSCRIBE: Byte = 0x03
    const val OP_UNSUBSCRIBE: Byte = 0x04
    const val OP_UPLOAD_TX: Byte = 0x05
    const val OP_EPHEMERAL_DELTA: Byte = 0x07
    const val OP_HELLO_ACK: Byte = 0x81.toByte()
    const val OP_SUB_ACK: Byte = 0x82.toByte()
    const val OP_BOOTSTRAP_BEGIN: Byte = 0x83.toByte()
    const val OP_BOOTSTRAP_END: Byte = 0x85.toByte()
    const val CAP_EPHEMERAL: Long = 1L shl 2

    private fun MutableList<Byte>.writeUvarint(v: Long) {
        var value = v.toULong()
        while (true) {
            val b = (value and 0x7FuL).toInt()
            value = value shr 7
            if (value != 0uL) {
                add((b or 0x80).toByte())
            } else {
                add(b.toByte())
                return
            }
        }
    }

    private fun MutableList<Byte>.writeU32Le(v: Int) {
        add((v and 0xFF).toByte())
        add(((v ushr 8) and 0xFF).toByte())
        add(((v ushr 16) and 0xFF).toByte())
        add(((v ushr 24) and 0xFF).toByte())
    }

    private fun MutableList<Byte>.writeU64Le(v: Long) {
        for (shift in 0 until 64 step 8) {
            add(((v ushr shift) and 0xFFL).toByte())
        }
    }

    private fun MutableList<Byte>.writeString(s: String) {
        val raw = s.encodeToByteArray()
        writeUvarint(raw.size.toLong())
        for (b in raw) add(b)
    }

    private fun MutableList<Byte>.writeBytes(data: ByteArray) {
        writeUvarint(data.size.toLong())
        for (b in data) add(b)
    }

    private fun frame(opcode: Byte, payload: List<Byte>, reqId: Byte = 0): ByteArray {
        val out = ByteArray(4 + payload.size)
        out[0] = MAGIC
        out[1] = VERSION_PLAIN
        out[2] = opcode
        out[3] = reqId
        for (i in payload.indices) out[4 + i] = payload[i]
        return out
    }

    fun helloAck(reqId: Byte = 0): ByteArray {
        val p = mutableListOf<Byte>()
        p.writeU64Le(1_000_000L)
        p.writeU32Le(42)
        p.writeUvarint(CAP_EPHEMERAL)
        p.writeUvarint(4L * 1024L * 1024L)
        p.writeUvarint(0L) // tables
        return frame(OP_HELLO_ACK, p, reqId)
    }

    fun subAck(scopeKey: String, status: Int, watermarkSeq: Long, reqId: Byte = 0): ByteArray {
        val p = mutableListOf<Byte>()
        p.writeUvarint(1L)
        p.writeString(scopeKey)
        p.add((status and 0xFF).toByte())
        p.writeU64Le(watermarkSeq)
        p.writeString("")
        return frame(OP_SUB_ACK, p, reqId)
    }

    fun bootstrapBegin(scopeKey: String, watermarkSeq: Long, reqId: Byte = 0): ByteArray {
        val p = mutableListOf<Byte>()
        p.writeString(scopeKey)
        p.writeU64Le(watermarkSeq)
        p.writeU64Le(2_000_000L)
        p.writeUvarint(0L)
        return frame(OP_BOOTSTRAP_BEGIN, p, reqId)
    }

    fun bootstrapEnd(scopeKey: String, watermarkSeq: Long, reqId: Byte = 0): ByteArray {
        val p = mutableListOf<Byte>()
        p.writeString(scopeKey)
        p.writeU64Le(watermarkSeq)
        return frame(OP_BOOTSTRAP_END, p, reqId)
    }

    fun ephemeralDelta(
        scopeKey: String,
        streamId: ByteArray,
        seq: Long,
        payload: ByteArray,
        reqId: Byte = 0
    ): ByteArray {
        val p = mutableListOf<Byte>()
        p.writeString(scopeKey)
        for (b in streamId) p.add(b)
        p.writeU64Le(seq)
        p.writeBytes(payload)
        return frame(OP_EPHEMERAL_DELTA, p, reqId)
    }
}

private class MockSyncV2NativeWebSocket(
    private val autoHandshake: Boolean = true
) : LatticeWebSocket {
    private var currentState: WebSocketState = WebSocketState.CLOSED
    val connectedUrls = mutableListOf<String>()
    val sentFrames = mutableListOf<Pair<WebSocketMessageType, ByteArray>>()
    var disconnected = false

    override var onOpen: (() -> Unit)? = null
    override var onMessage: ((WebSocketMessageType, ByteArray) -> Unit)? = null
    override var onError: ((String) -> Unit)? = null
    override var onClose: ((Int, String) -> Unit)? = null

    override fun connect(url: String, headers: Map<String, String>) {
        connectedUrls += url
        currentState = WebSocketState.OPEN
        onOpen?.invoke()
    }

    override fun disconnect() {
        disconnected = true
        currentState = WebSocketState.CLOSED
    }

    override fun state(): WebSocketState = currentState

    override fun send(type: WebSocketMessageType, data: ByteArray) {
        sentFrames += type to data.copyOf()
        if (
            autoHandshake &&
            type == WebSocketMessageType.BINARY &&
            data.size >= 4 &&
            data[0] == WireV2TestCodec.MAGIC &&
            data[2] == WireV2TestCodec.OP_HELLO
        ) {
            onMessage?.invoke(WebSocketMessageType.BINARY, WireV2TestCodec.helloAck(reqId = data[3]))
        }
    }

    fun sentOpcodes(): List<Byte> = sentFrames
        .filter { (t, d) -> t == WebSocketMessageType.BINARY && d.size >= 4 && d[0] == WireV2TestCodec.MAGIC }
        .map { (_, d) -> d[2] }

    fun deliverBinary(frame: ByteArray) {
        onMessage?.invoke(WebSocketMessageType.BINARY, frame)
    }
}

class Lattice400SyncV2NativeTests {
    private val paths = mutableListOf<String>()
    private val dbs = mutableListOf<Lattice>()

    private fun freshPath(tag: String): String {
        val p = "/tmp/lattice_400_native_${tag}_${Random.nextLong().toULong().toString(16)}.sqlite"
        paths += p
        return p
    }

    @BeforeTest
    fun setup() {
        Lattice.registerFactory(NativeScopedItem::class) { NativeScopedItem() }
        Lattice.registerHydrationFactory(NativeScopedItem::class) { h ->
            NativeScopedItem(h, LatticeHydrationMarker)
        }
        Lattice.registerFactory(NativeScopedLeaf::class) { NativeScopedLeaf() }
        Lattice.registerHydrationFactory(NativeScopedLeaf::class) { h ->
            NativeScopedLeaf(h, LatticeHydrationMarker)
        }
        Lattice.registerFactory(NativeScopedFolder::class) { NativeScopedFolder() }
        Lattice.registerHydrationFactory(NativeScopedFolder::class) { h ->
            NativeScopedFolder(h, LatticeHydrationMarker)
        }
        Lattice.registerFactory(NativeHistoryItem::class) { NativeHistoryItem() }
        Lattice.registerHydrationFactory(NativeHistoryItem::class) { h ->
            NativeHistoryItem(h, LatticeHydrationMarker)
        }
    }

    @AfterTest
    fun teardown() {
        dbs.asReversed().forEach { runCatching { it.close() } }
        dbs.clear()
        // Restore default Ktor factory so subsequent sync tests use real WebSockets
        LatticeNetworkBridge.setGlobalFactory(KtorWebSocketFactory())
        paths.forEach { Lattice.deleteDatabase(it) }
        paths.clear()
    }

    @Test
    fun testScopedLatticeIsolationQueryCountAndScopedUnique() {
        val db = Lattice(freshPath("scoped"), NativeScopedItem::class).also { dbs += it }
        val alpha = db.scoped("room:alpha")
        val beta = db.scoped("room:beta")

        assertEquals("room:alpha", alpha.scopeKey)
        assertEquals("room:beta", beta.scopeKey)

        // Same @Unique slug MUST succeed across distinct scopes
        alpha.add(NativeScopedItem().apply {
            slug = "shared-slug"
            title = "Alpha First"
            score = 10
        })
        alpha.add(NativeScopedItem().apply {
            slug = "second-slug"
            title = "Alpha Second"
            score = 30
        })
        beta.add(NativeScopedItem().apply {
            slug = "shared-slug"
            title = "Beta First"
            score = 50
        })
        db.add(NativeScopedItem().apply {
            slug = "shared-slug"
            title = "Default First"
            score = 5
        })

        // Duplicate @Unique slug within the SAME scope MUST fail
        assertFailsWith<LatticeException> {
            alpha.add(NativeScopedItem().apply {
                slug = "shared-slug"
                title = "Alpha Duplicate"
                score = 99
            })
        }

        assertEquals(2, alpha.count<NativeScopedItem>())
        assertEquals(1, beta.count<NativeScopedItem>())
        assertEquals(1, db.scoped("default").count<NativeScopedItem>())
        assertEquals(0, db.scoped("room:empty").count<NativeScopedItem>())
        assertEquals(4, db.objects<NativeScopedItem>().count)

        val alphaOrdered = alpha.objects<NativeScopedItem>()
            .orderBy("score", SortOrder.DESCENDING)
            .toList()
        assertEquals(listOf("Alpha Second", "Alpha First"), alphaOrdered.map { it.title })

        val alphaFiltered = alpha.objects<NativeScopedItem>()
            .where { it.int("score") gte 20 }
        assertEquals(1, alphaFiltered.count)
        assertEquals("second-slug", alphaFiltered.first()?.slug)

        val betaItems = beta.objects<NativeScopedItem>().toList()
        assertEquals(listOf("Beta First"), betaItems.map { it.title })

        val fixedGid = "11111111-2222-4333-8444-555555555555"
        val preserved = beta.add(
            NativeScopedItem().apply {
                slug = "preserved"
                title = "Beta Preserved"
                score = 77
            },
            preservingGlobalId = fixedGid
        )
        assertEquals(fixedGid, preserved.globalId)
        assertEquals(2, beta.count<NativeScopedItem>())

        alpha.close()
        assertTrue(alpha.isClosed)
        alpha.close() // idempotent
        assertFailsWith<LatticeClosedException> {
            alpha.count<NativeScopedItem>()
        }
    }

    @Test
    fun testEvictScopeDeletesLocalRowsWithoutUpstreamDeleteAndResetsWatermark() {
        val sockets = mutableListOf<MockSyncV2NativeWebSocket>()
        val db = Lattice(
            freshPath("evict"),
            NativeScopedFolder::class,
            NativeScopedLeaf::class
        ).also { dbs += it }

        LatticeNetworkBridge.setGlobalFactory(object : LatticeWebSocketFactory {
            override fun createWebSocket(): LatticeWebSocket =
                MockSyncV2NativeWebSocket().also { sockets += it }
        })

        val cold = db.scoped("room:cold")
        val keep = db.scoped("room:keep")

        val coldFolder = cold.add(NativeScopedFolder().apply { name = "Cold" })
        coldFolder.items.add(NativeScopedLeaf().apply { label = "cold-1" })
        coldFolder.items.add(NativeScopedLeaf().apply { label = "cold-2" })

        val keepFolder = keep.add(NativeScopedFolder().apply { name = "Keep" })
        keepFolder.items.add(NativeScopedLeaf().apply { label = "keep-1" })

        assertEquals(1, cold.count<NativeScopedFolder>())
        assertEquals(2, cold.count<NativeScopedLeaf>())
        assertEquals(1, keep.count<NativeScopedFolder>())
        assertEquals(1, keep.count<NativeScopedLeaf>())

        db.enableSyncV2(
            SyncV2Config(
                wssEndpoint = "ws://localhost:9998/sync/v2",
                authMode = SyncV2AuthMode.BEARER,
                authToken = "tok-evict",
                clientId = "kt-evict",
                autoReconnect = false
            )
        )
        val ws = sockets.single()
        db.subscribe("room:cold")
        ws.deliverBinary(WireV2TestCodec.subAck("room:cold", status = 1, watermarkSeq = 17L))
        assertEquals(ScopeState.BOOTSTRAPPING, db.scopeStatus("room:cold").state)
        ws.deliverBinary(WireV2TestCodec.bootstrapBegin("room:cold", watermarkSeq = 17L))
        ws.deliverBinary(WireV2TestCodec.bootstrapEnd("room:cold", watermarkSeq = 17L))

        val beforeEvict = db.scopeStatus("room:cold")
        assertEquals(17L, beforeEvict.watermarkSeq)
        assertEquals(ScopeState.ACTIVE, beforeEvict.state)

        val deleteAuditBefore = NativeBridge.queryCount(
            db.nativeDbHandle,
            "AuditLog",
            "operation = 'DELETE'"
        )

        cold.evict()

        // Cold rows gone; keep rows untouched
        assertEquals(0, cold.count<NativeScopedFolder>())
        assertEquals(0, cold.count<NativeScopedLeaf>())
        assertEquals(1, keep.count<NativeScopedFolder>())
        assertEquals(1, keep.count<NativeScopedLeaf>())

        // Watermark reset to 0 and state UNSUBSCRIBED
        val afterEvict = db.scopeStatus("room:cold")
        assertEquals(0L, afterEvict.watermarkSeq)
        assertEquals(ScopeState.UNSUBSCRIBED, afterEvict.state)

        // EVICT != DELETE: zero new DELETE entries in AuditLog, zero outbox rows, UNSUBSCRIBE sent
        val deleteAuditAfter = NativeBridge.queryCount(
            db.nativeDbHandle,
            "AuditLog",
            "operation = 'DELETE'"
        )
        assertEquals(deleteAuditBefore, deleteAuditAfter)
        assertEquals(
            0,
            NativeBridge.queryCount(
                db.nativeDbHandle,
                "_lattice_sync_outbox_v2",
                "scope_key = 'room:cold'"
            )
        )
        assertTrue(WireV2TestCodec.OP_UNSUBSCRIBE in ws.sentOpcodes())

        db.disableSyncV2()
    }

    @Test
    fun testLocalHistoryModes() {
        // 1. NONE -> 0 AuditLog rows
        val noneDb = Lattice(
            LatticeConfiguration(
                path = freshPath("hist_none"),
                localHistoryMode = LocalHistoryMode.NONE
            ),
            NativeHistoryItem::class
        ).also { dbs += it }
        repeat(10) { i ->
            noneDb.add(NativeHistoryItem().apply {
                note = "none-$i"
                seq = i
            })
        }
        assertEquals(10, noneDb.objects<NativeHistoryItem>().count)
        assertEquals(0, NativeBridge.queryCount(noneDb.nativeDbHandle, "AuditLog", null))

        // 2. BOUNDED_HEADER_RING -> capped at localHistoryMaxRows
        val ringDb = Lattice(
            LatticeConfiguration(
                path = freshPath("hist_ring"),
                localHistoryMode = LocalHistoryMode.BOUNDED_HEADER_RING,
                localHistoryMaxRows = 5L
            ),
            NativeHistoryItem::class
        ).also { dbs += it }
        repeat(15) { i ->
            ringDb.add(NativeHistoryItem().apply {
                note = "ring-$i"
                seq = i
            })
        }
        assertEquals(15, ringDb.objects<NativeHistoryItem>().count)
        val ringCount = NativeBridge.queryCount(ringDb.nativeDbHandle, "AuditLog", null)
        assertTrue(ringCount in 1..5, "Expected 1..5 AuditLog rows in bounded ring, got $ringCount")

        // 3. FULL_AUDIT_LOG -> records all inserts
        val fullDb = Lattice(
            LatticeConfiguration(
                path = freshPath("hist_full"),
                localHistoryMode = LocalHistoryMode.FULL_AUDIT_LOG
            ),
            NativeHistoryItem::class
        ).also { dbs += it }
        repeat(10) { i ->
            fullDb.add(NativeHistoryItem().apply {
                note = "full-$i"
                seq = i
            })
        }
        val fullCount = NativeBridge.queryCount(fullDb.nativeDbHandle, "AuditLog", null)
        assertTrue(fullCount >= 10, "Expected >= 10 AuditLog rows in FULL_AUDIT_LOG mode, got $fullCount")
    }

    @Test
    fun testOfflineSubscribeUnsubscribeStatusAndPinning() {
        val db = Lattice(freshPath("offline_scopes"), NativeScopedItem::class).also { dbs += it }

        val initial = db.scopeStatus("room:offline-1")
        assertEquals("room:offline-1", initial.scopeKey)
        assertEquals(0L, initial.watermarkSeq)
        assertEquals(ScopeState.UNSUBSCRIBED, initial.state)
        assertFalse(initial.pinned)

        db.subscribe("room:offline-1", "room:offline-2")
        assertTrue(db.scopeStatus("room:offline-1").state != ScopeState.UNSUBSCRIBED)
        assertTrue(db.scopeStatus("room:offline-2").state != ScopeState.UNSUBSCRIBED)

        db.setScopePinned("room:offline-1", true)
        assertTrue(db.scopeStatus("room:offline-1").pinned)
        db.setScopePinned("room:offline-1", false)
        assertFalse(db.scopeStatus("room:offline-1").pinned)

        val scoped2 = db.scoped("room:offline-2")
        scoped2.setPinned(true)
        assertTrue(scoped2.status().pinned)
        scoped2.setPinned(false)
        assertFalse(scoped2.status().pinned)

        db.unsubscribe("room:offline-1")
        assertEquals(ScopeState.UNSUBSCRIBED, db.scopeStatus("room:offline-1").state)
        assertTrue(db.scopeStatus("room:offline-2").state != ScopeState.UNSUBSCRIBED)
    }

    @Test
    fun testSyncV2EnableEphemeralObserverAndRefreshAuthLifecycle() {
        val sockets = mutableListOf<MockSyncV2NativeWebSocket>()
        val db = Lattice(freshPath("syncv2_lifecycle"), NativeScopedItem::class).also { dbs += it }

        LatticeNetworkBridge.setGlobalFactory(object : LatticeWebSocketFactory {
            override fun createWebSocket(): LatticeWebSocket =
                MockSyncV2NativeWebSocket().also { sockets += it }
        })

        val received = mutableListOf<EphemeralDelta>()
        val observer = db.observeEphemeral { delta -> received += delta }
        assertTrue(observer.isActive)

        db.enableSyncV2(
            SyncV2Config(
                wssEndpoint = "ws://localhost:9997/sync/v2",
                authMode = SyncV2AuthMode.BEARER,
                authToken = "initial-tok",
                clientId = "kt-syncv2-client",
                enableZstd = false,
                enableIntern = true,
                autoReconnect = false
            )
        )

        val ws = sockets.single()
        assertEquals(listOf("ws://localhost:9997/sync/v2"), ws.connectedUrls)
        assertTrue(WireV2TestCodec.OP_HELLO in ws.sentOpcodes())

        db.subscribe(listOf("room:stream"))
        assertTrue(WireV2TestCodec.OP_SUBSCRIBE in ws.sentOpcodes())
        ws.deliverBinary(WireV2TestCodec.subAck("room:stream", status = 1, watermarkSeq = 9L))
        assertEquals(ScopeState.BOOTSTRAPPING, db.scopeStatus("room:stream").state)
        ws.deliverBinary(WireV2TestCodec.bootstrapBegin("room:stream", watermarkSeq = 9L))
        ws.deliverBinary(WireV2TestCodec.bootstrapEnd("room:stream", watermarkSeq = 9L))
        assertEquals(ScopeState.ACTIVE, db.scopeStatus("room:stream").state)
        assertEquals(9L, db.scopeStatus("room:stream").watermarkSeq)

        val streamId = ByteArray(16) { (it + 1).toByte() }
        val outbound = EphemeralDelta(
            scopeKey = "room:stream",
            streamId = streamId,
            seq = 1L,
            payload = "delta-1".encodeToByteArray()
        )
        db.sendEphemeral(outbound)
        assertEquals(1, ws.sentOpcodes().count { it == WireV2TestCodec.OP_EPHEMERAL_DELTA })

        val inboundStream = ByteArray(16) { (0xA0 + it).toByte() }
        val inboundBytes = byteArrayOf(0x00, 0x41, 0x42, 0xFF.toByte())
        ws.deliverBinary(
            WireV2TestCodec.ephemeralDelta("room:stream", inboundStream, 42L, inboundBytes)
        )
        assertEquals(1, received.size)
        assertEquals("room:stream", received[0].scopeKey)
        assertContentEquals(inboundStream, received[0].streamId)
        assertEquals(42L, received[0].seq)
        assertContentEquals(inboundBytes, received[0].payload)

        observer.cancel()
        assertFalse(observer.isActive)
        ws.deliverBinary(
            WireV2TestCodec.ephemeralDelta("room:stream", inboundStream, 43L, "ignored".encodeToByteArray())
        )
        assertEquals(1, received.size)

        db.refreshSyncAuth("rotated-tok", SyncV2AuthMode.BEARER)
        assertTrue(WireV2TestCodec.OP_AUTH_REFRESH in ws.sentOpcodes())
        assertFalse(ws.disconnected)

        db.disableSyncV2()
        assertTrue(ws.disconnected)

        assertFailsWith<LatticeException> {
            db.sendEphemeral(outbound)
        }
    }

    @Test
    fun testScopedResultsThrowsLatticeClosedExceptionAfterScopeCloses() {
        val db = Lattice(freshPath("scoped_results_closed"), NativeScopedItem::class).also { dbs += it }
        val escapedResults = db.scoped("room:closed").use { scope ->
            scope.add(NativeScopedItem().apply { slug = "k1"; title = "Alive"; score = 7 })
            val res = scope.objects<NativeScopedItem>()
            assertEquals(1, res.count)
            assertEquals(listOf("Alive"), res.toList().map { it.title })
            res
        }

        // Regression (#88): Results<T> escaping a closed ScopedLattice must throw
        // LatticeClosedException cleanly rather than dereferencing a freed native handle.
        assertFailsWith<LatticeClosedException> { escapedResults.count }
        assertFailsWith<LatticeClosedException> { escapedResults.toList() }
        assertFailsWith<LatticeClosedException> {
            escapedResults.where { it.int("score") gte 0 }.toList()
        }
        assertFailsWith<LatticeClosedException> { escapedResults.deleteAll() }
        assertFailsWith<LatticeClosedException> { escapedResults.observe {} }
    }

    @Test
    fun testLocalWritesCaptureIntoOutboxV2AndRollbackDoesNot() {
        val sockets = mutableListOf<MockSyncV2NativeWebSocket>()
        val db = Lattice(
            LatticeConfiguration(
                path = freshPath("outbox_v2_capture"),
                localHistoryMode = LocalHistoryMode.NONE
            ),
            NativeScopedItem::class
        ).also { dbs += it }

        LatticeNetworkBridge.setGlobalFactory(object : LatticeWebSocketFactory {
            override fun createWebSocket(): LatticeWebSocket =
                MockSyncV2NativeWebSocket(autoHandshake = false).also { sockets += it }
        })

        db.enableSyncV2(
            SyncV2Config(
                wssEndpoint = "ws://localhost:9995/sync/v2",
                authMode = SyncV2AuthMode.BEARER,
                authToken = "tok-outbox",
                clientId = "kt-outbox-test",
                enableZstd = false,
                enableIntern = false,
                autoReconnect = false
            )
        )

        val ws = sockets.single()
        assertTrue(WireV2TestCodec.OP_HELLO in ws.sentOpcodes())
        val helloReqId = ws.sentFrames.first().second[3]

        // 1. Rolled-back transaction must NOT enqueue into _lattice_sync_outbox_v2
        val rbScope = db.scoped("room:rollback")
        assertFailsWith<IllegalStateException> {
            db.transaction {
                rbScope.add(NativeScopedItem().apply { slug = "rb-1"; title = "Rolled Back"; score = 1 })
                throw IllegalStateException("abort-txn")
            }
        }
        assertEquals(0, rbScope.count<NativeScopedItem>())
        assertEquals(
            0,
            NativeBridge.queryCount(db.nativeDbHandle, "_lattice_sync_outbox_v2", "scope_key = 'room:rollback'")
        )

        // 2. Committed inserts, managed update, batched transaction, and remove capture into _lattice_sync_outbox_v2
        val alpha = db.scoped("room:alpha")
        val beta = db.scoped("room:beta")

        val a1 = alpha.add(NativeScopedItem().apply { slug = "a-1"; title = "Alpha Initial"; score = 10 })
        a1.title = "Alpha Updated"

        val b1 = db.transaction {
            val first = beta.add(NativeScopedItem().apply { slug = "b-1"; title = "Beta One"; score = 20 })
            beta.add(NativeScopedItem().apply { slug = "b-2"; title = "Beta Two"; score = 30 })
            first
        }
        db.remove(b1)

        assertEquals(0, NativeBridge.queryCount(db.nativeDbHandle, "AuditLog", null))
        assertTrue(
            NativeBridge.queryCount(
                db.nativeDbHandle,
                "_lattice_sync_outbox_v2",
                "scope_key = 'room:alpha' AND hlc > 0 AND length(instructions_blob) > 0 AND in_flight = 0"
            ) >= 1
        )
        assertTrue(
            NativeBridge.queryCount(
                db.nativeDbHandle,
                "_lattice_sync_outbox_v2",
                "scope_key = 'room:beta' AND hlc > 0 AND length(instructions_blob) > 0 AND in_flight = 0"
            ) >= 1
        )
        assertEquals(
            0,
            NativeBridge.queryCount(db.nativeDbHandle, "_lattice_sync_outbox_v2", "scope_key = 'room:rollback'")
        )

        // 3. Completing HELLO_ACK flushes buffered outbox_v2 rows via UPLOAD_TX (0x05)
        ws.deliverBinary(WireV2TestCodec.helloAck(reqId = helloReqId))
        assertTrue(WireV2TestCodec.OP_UPLOAD_TX in ws.sentOpcodes())

        db.disableSyncV2()
    }
}
