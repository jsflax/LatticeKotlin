package com.lattice

import kotlin.reflect.KClass

/**
 * Lightweight view of a [Lattice] store bound to a single `scopeKey`.
 *
 * Created via [Lattice.scoped]. Objects added through a [ScopedLattice] are stamped
 * with `scopeKey`, and queries/counts automatically isolate rows to that scope.
 */
class ScopedLattice internal constructor(
    internal val lattice: Lattice,
    val scopeKey: String,
    internal var scopedHandle: Long
) : AutoCloseable {

    val isClosed: Boolean
        get() = lattice.isClosed || scopedHandle == 0L

    private fun requireOpenHandle(): Long {
        val h = scopedHandle
        if (lattice.isClosed || h == 0L) {
            throw LatticeClosedException("ScopedLattice('$scopeKey') is closed")
        }
        return h
    }

    /**
     * Add an unmanaged object stamped into [scopeKey].
     */
    fun <T : LatticeObject> add(obj: T): T =
        lattice.scopedAdd(requireOpenHandle(), obj)

    /**
     * Add an unmanaged object stamped into [scopeKey] with a specific [preservingGlobalId].
     */
    fun <T : LatticeObject> add(obj: T, preservingGlobalId: String): T =
        lattice.scopedAdd(requireOpenHandle(), obj, preservingGlobalId)

    /**
     * Return a live [Results] query automatically isolated to [scopeKey].
     */
    fun <T : LatticeObject> objects(type: KClass<T>): Results<T> {
        val h = requireOpenHandle()
        val tableName = lattice.tableNameFor(type)
        return Results(
            tableName = tableName,
            type = type,
            lattice = lattice,
            scopedHandle = h,
            scopeKey = scopeKey
        )
    }

    /**
     * Count objects of [type] belonging to [scopeKey].
     */
    fun <T : LatticeObject> count(type: KClass<T>): Int {
        val h = requireOpenHandle()
        val tableName = lattice.tableNameFor(type)
        return lattice.scopedQueryCount(h, tableName, null)
    }

    /**
     * Locally evict all rows for [scopeKey] without emitting upstream deletes (`EVICT != DELETE`).
     */
    fun evict() {
        requireOpenHandle()
        lattice.evictScope(scopeKey)
    }

    /**
     * Inspect persisted local Sync v2 status (watermark, state, pinned) for [scopeKey].
     */
    fun status(): ScopeStatus {
        requireOpenHandle()
        return lattice.scopeStatus(scopeKey)
    }

    /**
     * Mark or unmark [scopeKey] as pinned (exempt from cold-scope LRU eviction).
     */
    fun setPinned(pinned: Boolean) {
        requireOpenHandle()
        lattice.setScopePinned(scopeKey, pinned)
    }

    /**
     * Release the underlying native `lattice_scoped_t*` handle (idempotent).
     */
    override fun close() {
        val h = scopedHandle
        if (h != 0L) {
            scopedHandle = 0L
            lattice.arena.reapScoped(h)
        }
    }
}

inline fun <reified T : LatticeObject> ScopedLattice.objects(): Results<T> = objects(T::class)
inline fun <reified T : LatticeObject> ScopedLattice.count(): Int = count(T::class)
