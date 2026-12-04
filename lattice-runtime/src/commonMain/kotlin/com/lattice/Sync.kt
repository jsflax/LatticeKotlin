package com.lattice

import kotlinx.serialization.Serializable

@LatticeEnum
enum class Operation {
    INSERT,
    UPDATE,
    DELETE
}

/**
 * Sync authentication mode (mirrors `lattice::sync_authentication`).
 */
enum class SyncAuthMode(val code: Int) {
    /** Requires non-empty [LatticeConfiguration.authorizationToken]. */
    BEARER_TOKEN(0),
    /** Transport manages credentials externally (e.g. custom headers / IPC). */
    TRANSPORT_MANAGED(1)
}

/**
 * Controls how WebSocket sync lifecycle is started and owned on a [Lattice] store.
 */
enum class BackgroundSyncMode {
    /** Start continuous WebSocket sync immediately when the store opens (default). */
    AUTOMATIC,
    /** Open local SQLite storage immediately without starting WebSocket sync until [Lattice.resumeBackgroundSync] or [Lattice.syncOnce]. */
    DEFERRED,
    /** Application/OS-managed background sync lifecycle (`background_sync_managed = true`). Starts suspended until [Lattice.resumeBackgroundSync] or [Lattice.syncOnce]. */
    MANAGED
}

/**
 * Outcome of one bounded finite sync attempt ([Lattice.syncOnce]).
 */
enum class SyncOnceResult {
    /** Pending upload prefix and initial server catch-up replay both completed. */
    COMPLETED,
    /** Time budget expired or the attempt was cancelled before completion was confirmed. */
    BUDGET_EXHAUSTED,
    /** Another foreground or finite sync session already owns sync on this store; left running. */
    ALREADY_RUNNING,
    /** Store is closed or sync ownership is currently unavailable. */
    UNAVAILABLE
}

/**
 * Snapshot of upload/download sync progress across attached synchronizers.
 */
data class SyncProgress(
    val pendingUpload: Long = 0L,
    val totalUpload: Long = 0L,
    val acked: Long = 0L,
    val received: Long = 0L
)

/**
 * Local AuditLog trigger generation & retention policy (Epoch 10 / LatticeCore 4.0.0).
 */
enum class LocalHistoryMode(val code: Int) {
    /** Disable model AuditLog triggers entirely (zero local AuditLog overhead). */
    NONE(0),
    /** Retain only a bounded header ring in AuditLog (`localHistoryMaxRows`, default 8192). */
    BOUNDED_HEADER_RING(1),
    /** Retain full AuditLog history (legacy default). */
    FULL_AUDIT_LOG(2);

    companion object {
        fun fromCode(code: Int): LocalHistoryMode =
            entries.firstOrNull { it.code == code } ?: FULL_AUDIT_LOG
    }
}

/**
 * Authentication mode for binary Sync v2 sessions (`lattice.sync.v2`).
 */
enum class SyncV2AuthMode(val code: Int) {
    BEARER(0),
    TRANSPORT_MANAGED(1);

    companion object {
        fun fromCode(code: Int): SyncV2AuthMode =
            entries.firstOrNull { it.code == code } ?: BEARER
    }
}

/**
 * Per-scope Sync v2 subscription state persisted in `_lattice_scopes.state`.
 */
enum class ScopeState(val code: Int) {
    UNSUBSCRIBED(0),
    SUBSCRIBING(1),
    ACTIVE(2),
    BOOTSTRAPPING(3),
    DENIED(4);

    companion object {
        fun fromCode(code: Int): ScopeState =
            entries.firstOrNull { it.code == code } ?: UNSUBSCRIBED
    }
}

/**
 * Snapshot of a single scope's local Sync v2 watermark, state, and pin flag.
 */
data class ScopeStatus(
    val scopeKey: String,
    val watermarkSeq: Long = 0L,
    val state: ScopeState = ScopeState.UNSUBSCRIBED,
    val pinned: Boolean = false
)

/**
 * Configuration for attaching and starting binary Sync v2 (`lattice.sync.v2`) on an open [Lattice].
 */
data class SyncV2Config(
    val wssEndpoint: String,
    val authMode: SyncV2AuthMode = SyncV2AuthMode.BEARER,
    val authToken: String? = null,
    val clientId: String? = null,
    val actorHash: Long = 0L,
    val schemaDigest: ByteArray? = null,
    val pinnedServerCertificateSha256: String? = null,
    val maxFrameBytes: Int = 0,
    val enableZstd: Boolean = false,
    val enableIntern: Boolean = true,
    val autoReconnect: Boolean = true
) {
    init {
        require(wssEndpoint.isNotBlank()) { "SyncV2Config.wssEndpoint must not be blank" }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SyncV2Config) return false
        return wssEndpoint == other.wssEndpoint &&
            authMode == other.authMode &&
            authToken == other.authToken &&
            clientId == other.clientId &&
            actorHash == other.actorHash &&
            schemaDigest.contentEquals(other.schemaDigest) &&
            pinnedServerCertificateSha256 == other.pinnedServerCertificateSha256 &&
            maxFrameBytes == other.maxFrameBytes &&
            enableZstd == other.enableZstd &&
            enableIntern == other.enableIntern &&
            autoReconnect == other.autoReconnect
    }

    override fun hashCode(): Int {
        var result = wssEndpoint.hashCode()
        result = 31 * result + authMode.hashCode()
        result = 31 * result + (authToken?.hashCode() ?: 0)
        result = 31 * result + (clientId?.hashCode() ?: 0)
        result = 31 * result + actorHash.hashCode()
        result = 31 * result + (schemaDigest?.contentHashCode() ?: 0)
        result = 31 * result + (pinnedServerCertificateSha256?.hashCode() ?: 0)
        result = 31 * result + maxFrameBytes
        result = 31 * result + enableZstd.hashCode()
        result = 31 * result + enableIntern.hashCode()
        result = 31 * result + autoReconnect.hashCode()
        return result
    }
}

/**
 * Unlogged ephemeral sideband delta payload (e.g., 20 Hz LLM token / stdout streaming).
 */
data class EphemeralDelta(
    val scopeKey: String,
    val streamId: ByteArray,
    val seq: Long,
    val payload: ByteArray
) {
    init {
        require(scopeKey.isNotEmpty()) { "EphemeralDelta.scopeKey must not be empty" }
        require(streamId.size == 16) { "EphemeralDelta.streamId must be 16 raw UUID bytes, got ${streamId.size}" }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is EphemeralDelta) return false
        return scopeKey == other.scopeKey &&
            streamId.contentEquals(other.streamId) &&
            seq == other.seq &&
            payload.contentEquals(other.payload)
    }

    override fun hashCode(): Int {
        var result = scopeKey.hashCode()
        result = 31 * result + streamId.contentHashCode()
        result = 31 * result + seq.hashCode()
        result = 31 * result + payload.contentHashCode()
        return result
    }
}

@Model
class AuditLog {
    var operation: Operation = Operation.INSERT
    var tableName: String = ""
    var rowId: Long = 0L
    var rowGlobalId: String = ""
    var timestamp: Long = 0L
    var changed: String = "{}"
}

@Serializable
sealed class ServerSentEvent {
    @Serializable
    data class FullModel(
        val tableName: String,
        val globalId: String,
        val data: String
    ) : ServerSentEvent()

    @Serializable
    data class ModelChange(
        val tableName: String,
        val operation: String,
        val globalId: String,
        val data: String
    ) : ServerSentEvent()
}

@Serializable
data class SyncResponse(
    val events: List<ServerSentEvent>,
    val checkpoint: String? = null
)
