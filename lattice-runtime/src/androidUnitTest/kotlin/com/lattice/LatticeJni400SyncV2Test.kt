package com.lattice

import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@Model(tableName = "jni_v4_scoped_items")
class JniScopedItem {
    @Unique
    var slug: String = ""
    var title: String = ""
    var score: Int = 0
}

@Model(tableName = "jni_v4_history_items")
class JniHistoryItem {
    var note: String = ""
}

private object JniWireV2Codec {
    const val MAGIC: Byte = 0x4C
    const val VERSION_PLAIN: Byte = 0x20
    const val OP_HELLO: Byte = 0x01
    const val OP_AUTH_REFRESH: Byte = 0x02
    const val OP_SUBSCRIBE: Byte = 0x03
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
            if (value != 0uL) add((b or 0x80).toByte()) else { add(b.toByte()); return }
        }
    }

    private fun MutableList<Byte>.writeU32Le(v: Int) {
        add((v and 0xFF).toByte())
        add(((v ushr 8) and 0xFF).toByte())
        add(((v ushr 16) and 0xFF).toByte())
        add(((v ushr 24) and 0xFF).toByte())
    }

    private fun MutableList<Byte>.writeU64Le(v: Long) {
        for (shift in 0 until 64 step 8) add(((v ushr shift) and 0xFFL).toByte())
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
        p.writeUvarint(0L)
        return frame(OP_HELLO_ACK, p, reqId)
    }

    fun subAck(scopeKey: String, status: Int, watermarkSeq: Long): ByteArray {
        val p = mutableListOf<Byte>()
        p.writeUvarint(1L)
        p.writeString(scopeKey)
        p.add((status and 0xFF).toByte())
        p.writeU64Le(watermarkSeq)
        p.writeString("")
        return frame(OP_SUB_ACK, p)
    }

    fun bootstrapBegin(scopeKey: String, watermarkSeq: Long): ByteArray {
        val p = mutableListOf<Byte>()
        p.writeString(scopeKey)
        p.writeU64Le(watermarkSeq)
        p.writeU64Le(2_000_000L)
        p.writeUvarint(0L)
        return frame(OP_BOOTSTRAP_BEGIN, p)
    }

    fun bootstrapEnd(scopeKey: String, watermarkSeq: Long): ByteArray {
        val p = mutableListOf<Byte>()
        p.writeString(scopeKey)
        p.writeU64Le(watermarkSeq)
        return frame(OP_BOOTSTRAP_END, p)
    }

    fun ephemeralDelta(scopeKey: String, streamId: ByteArray, seq: Long, payload: ByteArray): ByteArray {
        val p = mutableListOf<Byte>()
        p.writeString(scopeKey)
        for (b in streamId) p.add(b)
        p.writeU64Le(seq)
        p.writeBytes(payload)
        return frame(OP_EPHEMERAL_DELTA, p)
    }
}

private class MockSyncV2JniWebSocket(
    private val autoHandshake: Boolean = true
) : LatticeWebSocket {
    @Volatile
    private var wsState: WebSocketState = WebSocketState.CLOSED
    val sentFrames = CopyOnWriteArrayList<Pair<WebSocketMessageType, ByteArray>>()
    @Volatile
    var disconnected = false

    override var onOpen: (() -> Unit)? = null
    override var onMessage: ((WebSocketMessageType, ByteArray) -> Unit)? = null
    override var onError: ((String) -> Unit)? = null
    override var onClose: ((Int, String) -> Unit)? = null

    override fun connect(url: String, headers: Map<String, String>) {
        wsState = WebSocketState.OPEN
        onOpen?.invoke()
    }

    override fun disconnect() {
        disconnected = true
        wsState = WebSocketState.CLOSED
    }

    override fun state(): WebSocketState = wsState

    override fun send(type: WebSocketMessageType, data: ByteArray) {
        sentFrames += type to data.copyOf()
        if (
            autoHandshake &&
            type == WebSocketMessageType.BINARY &&
            data.size >= 4 &&
            data[0] == JniWireV2Codec.MAGIC &&
            data[2] == JniWireV2Codec.OP_HELLO
        ) {
            onMessage?.invoke(WebSocketMessageType.BINARY, JniWireV2Codec.helloAck(reqId = data[3]))
        }
    }

    fun sentOpcodes(): List<Byte> = sentFrames
        .filter { (t, d) -> t == WebSocketMessageType.BINARY && d.size >= 4 && d[0] == JniWireV2Codec.MAGIC }
        .map { (_, d) -> d[2] }

    fun deliverBinary(frame: ByteArray) {
        onMessage?.invoke(WebSocketMessageType.BINARY, frame)
    }
}

class LatticeJni400SyncV2Test {
    private val tempFiles = mutableListOf<File>()
    private val openDbs = mutableListOf<Lattice>()
    private val sockets = CopyOnWriteArrayList<MockSyncV2JniWebSocket>()

    private fun freshDbFile(prefix: String): File {
        val f = File.createTempFile("lattice_jni_400_${prefix}_", ".sqlite")
        f.delete()
        tempFiles += f
        return f
    }

    @BeforeTest
    fun setUp() {
        sockets.clear()
        LatticeNetworkBridge.setGlobalFactory(object : LatticeWebSocketFactory {
            override fun createWebSocket(): LatticeWebSocket =
                MockSyncV2JniWebSocket().also { sockets += it }
        })
    }

    @AfterTest
    fun tearDown() {
        openDbs.asReversed().forEach { runCatching { it.close() } }
        openDbs.clear()
        LatticeNetworkBridge.initializeDefault()
        tempFiles.forEach { f -> Lattice.deleteDatabase(f.absolutePath) }
        tempFiles.clear()
    }

    @Test
    fun `jni scoped lattice isolation unique eviction local history and sync v2 lifecycle`() {
        val db = Lattice(freshDbFile("scoped").absolutePath, JniScopedItem::class).also { openDbs += it }
        val alpha = db.scoped("room:alpha")
        val beta = db.scoped("room:beta")

        alpha.add(JniScopedItem().apply { slug = "home"; title = "Alpha"; score = 10 })
        beta.add(JniScopedItem().apply { slug = "home"; title = "Beta"; score = 20 })
        assertFailsWith<LatticeException> {
            alpha.add(JniScopedItem().apply { slug = "home"; title = "Dup"; score = 30 })
        }

        assertEquals(1, alpha.count<JniScopedItem>())
        assertEquals(1, beta.count<JniScopedItem>())
        assertEquals(listOf("Alpha"), alpha.objects<JniScopedItem>().toList().map { it.title })

        db.subscribe("room:alpha")
        db.setScopePinned("room:alpha", true)
        assertTrue(db.scopeStatus("room:alpha").pinned)
        db.setScopePinned("room:alpha", false)
        assertFalse(db.scopeStatus("room:alpha").pinned)

        val received = CopyOnWriteArrayList<EphemeralDelta>()
        val obs = db.observeEphemeral { received += it }

        db.enableSyncV2(
            SyncV2Config(
                wssEndpoint = "ws://localhost:9996/sync/v2",
                authMode = SyncV2AuthMode.BEARER,
                authToken = "jni-tok",
                clientId = "jni-client",
                autoReconnect = false
            )
        )
        val ws = sockets.single()
        ws.deliverBinary(JniWireV2Codec.subAck("room:alpha", status = 1, watermarkSeq = 12L))
        assertEquals(ScopeState.BOOTSTRAPPING, db.scopeStatus("room:alpha").state)
        ws.deliverBinary(JniWireV2Codec.bootstrapBegin("room:alpha", watermarkSeq = 12L))
        ws.deliverBinary(JniWireV2Codec.bootstrapEnd("room:alpha", watermarkSeq = 12L))
        assertEquals(ScopeState.ACTIVE, db.scopeStatus("room:alpha").state)
        assertEquals(12L, db.scopeStatus("room:alpha").watermarkSeq)

        val sid = ByteArray(16) { (it + 3).toByte() }
        db.sendEphemeral(EphemeralDelta("room:alpha", sid, 1L, "hi".encodeToByteArray()))
        assertEquals(1, ws.sentOpcodes().count { it == JniWireV2Codec.OP_EPHEMERAL_DELTA })

        ws.deliverBinary(JniWireV2Codec.ephemeralDelta("room:alpha", sid, 5L, byteArrayOf(1, 2, 3)))
        assertEquals(1, received.size)
        assertEquals(5L, received[0].seq)
        assertContentEquals(byteArrayOf(1, 2, 3), received[0].payload)
        obs.cancel()

        db.refreshSyncAuth("jni-tok-2", SyncV2AuthMode.BEARER)
        assertTrue(JniWireV2Codec.OP_AUTH_REFRESH in ws.sentOpcodes())

        alpha.evict()
        assertEquals(0, alpha.count<JniScopedItem>())
        assertEquals(1, beta.count<JniScopedItem>())
        assertEquals(0L, db.scopeStatus("room:alpha").watermarkSeq)
        assertEquals(ScopeState.UNSUBSCRIBED, db.scopeStatus("room:alpha").state)

        db.disableSyncV2()
        assertTrue(ws.disconnected)

        // LocalHistoryMode.NONE & BOUNDED_HEADER_RING via JNI openDbV2
        val noneDb = Lattice(
            LatticeConfiguration(path = freshDbFile("none").absolutePath, localHistoryMode = LocalHistoryMode.NONE),
            JniHistoryItem::class
        ).also { openDbs += it }
        repeat(8) { i -> noneDb.add(JniHistoryItem().apply { note = "n-$i" }) }
        assertEquals(0, NativeBridge.queryCount(noneDb.nativeDbHandle, "AuditLog", null))

        val ringDb = Lattice(
            LatticeConfiguration(
                path = freshDbFile("ring").absolutePath,
                localHistoryMode = LocalHistoryMode.BOUNDED_HEADER_RING,
                localHistoryMaxRows = 4L
            ),
            JniHistoryItem::class
        ).also { openDbs += it }
        repeat(10) { i -> ringDb.add(JniHistoryItem().apply { note = "r-$i" }) }
        val ringCount = NativeBridge.queryCount(ringDb.nativeDbHandle, "AuditLog", null)
        assertTrue(ringCount in 1..4, "Expected 1..4 AuditLog rows, got $ringCount")

        // Regression (#88): Results<T> escaping a closed ScopedLattice must throw LatticeClosedException
        val escaped = db.scoped("room:closed-jni").use { scope ->
            scope.add(JniScopedItem().apply { slug = "jni-closed"; title = "BeforeClose"; score = 5 })
            scope.objects<JniScopedItem>()
        }
        assertFailsWith<LatticeClosedException> { escaped.count }
        assertFailsWith<LatticeClosedException> { escaped.toList() }
        assertFailsWith<LatticeClosedException> {
            escaped.where { it.int("score") gte 0 }.toList()
        }
    }

    @Test
    fun `jni local writes capture into outbox v2 and rollback does not`() {
        val localSockets = CopyOnWriteArrayList<MockSyncV2JniWebSocket>()
        LatticeNetworkBridge.setGlobalFactory(object : LatticeWebSocketFactory {
            override fun createWebSocket(): LatticeWebSocket =
                MockSyncV2JniWebSocket(autoHandshake = false).also { localSockets += it }
        })

        val db = Lattice(
            LatticeConfiguration(
                path = freshDbFile("outbox_v2_jni").absolutePath,
                localHistoryMode = LocalHistoryMode.NONE
            ),
            JniScopedItem::class
        ).also { openDbs += it }

        db.enableSyncV2(
            SyncV2Config(
                wssEndpoint = "ws://localhost:9994/sync/v2",
                authMode = SyncV2AuthMode.BEARER,
                authToken = "jni-outbox-tok",
                clientId = "jni-outbox-client",
                enableZstd = false,
                enableIntern = false,
                autoReconnect = false
            )
        )

        val ws = localSockets.single()
        assertTrue(JniWireV2Codec.OP_HELLO in ws.sentOpcodes())
        val helloReqId = ws.sentFrames.first().second[3]

        val rbScope = db.scoped("room:rollback")
        assertFailsWith<IllegalStateException> {
            db.transaction {
                rbScope.add(JniScopedItem().apply { slug = "jni-rb"; title = "Rolled Back"; score = 1 })
                throw IllegalStateException("abort-jni-txn")
            }
        }
        assertEquals(0, rbScope.count<JniScopedItem>())
        assertEquals(
            0,
            NativeBridge.queryCount(db.nativeDbHandle, "_lattice_sync_outbox_v2", "scope_key = 'room:rollback'")
        )

        val alpha = db.scoped("room:alpha")
        val item = alpha.add(JniScopedItem().apply { slug = "jni-a1"; title = "Initial"; score = 10 })
        item.title = "Updated"

        val beta = db.scoped("room:beta")
        val b1 = db.transaction {
            val first = beta.add(JniScopedItem().apply { slug = "jni-b1"; title = "Beta 1"; score = 20 })
            beta.add(JniScopedItem().apply { slug = "jni-b2"; title = "Beta 2"; score = 30 })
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

        ws.deliverBinary(JniWireV2Codec.helloAck(reqId = helloReqId))
        assertTrue(JniWireV2Codec.OP_UPLOAD_TX in ws.sentOpcodes())

        db.disableSyncV2()
    }
}
