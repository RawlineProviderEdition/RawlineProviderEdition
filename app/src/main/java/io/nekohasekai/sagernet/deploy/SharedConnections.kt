package app.rawline.mobile.deploy

import java.io.IOException
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * One kept connection per id. Nothing here waits for the network while it holds the common lock, so [close] is safe on
 * the main thread even while a connection is being made: that one is dropped as soon as it is ready. A connection
 * nobody uses for [idleMs] closes itself, whichever screen or call had opened it.
 */
internal class SharedConnections<C : Any>(
    private val idleMs: Long, private val alive: (C) -> Boolean, private val disconnect: (C) -> Unit,
) {
    class Kept<C>(val identity: String, val connection: C)

    class Slot<C> {
        val connecting = Any()
        var kept: Kept<C>? = null
        var users = 0
        /** Grows with every [close]; a call that began before one gets no connection after it. */
        var epoch = 0
        var idle: ScheduledFuture<*>? = null
        /** Grows with every use; a closing that was already due when the connection was used again does nothing. */
        var turn = 0
    }

    class Lease<C>(val slot: Slot<C>, val connection: C, val reused: Boolean, val epoch: Int)

    private val slots = HashMap<String, Slot<C>>()
    private val worker = ScheduledThreadPoolExecutor(1) { Thread(it, "SSH close").apply { isDaemon = true } }.apply { removeOnCancelPolicy = true }

    fun open(id: String, identity: String, since: Int? = null, connect: () -> C): Lease<C> {
        val (slot, epoch) = synchronized(slots) {
            val slot = slots.getOrPut(id) { Slot() }
            slot.users++
            slot.idle?.cancel(false)
            slot.idle = null
            slot to (since ?: slot.epoch)
        }
        try {
            synchronized(slot.connecting) {
                val current = synchronized(slots) {
                    if (slot.epoch != epoch) throw closed()
                    slot.kept
                }
                if (current != null && current.identity == identity && alive(current.connection)) return Lease(slot, current.connection, true, epoch)
                val fresh = connect()
                val unwanted = synchronized(slots) {
                    if (slot.epoch == epoch) slot.kept?.connection.also { slot.kept = Kept(identity, fresh) } else fresh
                }
                unwanted?.let(::drop)
                if (unwanted === fresh) throw closed()
                return Lease(slot, fresh, false, epoch)
            }
        } catch (error: Throwable) {
            release(slot)
            throw error
        }
    }

    fun release(lease: Lease<C>) = release(lease.slot)

    private fun release(slot: Slot<C>) = synchronized(slots) {
        if (--slot.users > 0 || slot.kept == null) return@synchronized
        val turn = ++slot.turn
        slot.idle = worker.schedule(Runnable {
            synchronized(slots) { if (slot.users == 0 && slot.turn == turn) slot.kept.also { slot.kept = null } else null }?.let { runCatching { disconnect(it.connection) } }
        }, idleMs, TimeUnit.MILLISECONDS)
    }

    /** Forgets a connection that died in use. False when its screen was closed meanwhile: nothing may connect again then. */
    fun replace(lease: Lease<C>): Boolean {
        val current = synchronized(slots) {
            if (lease.slot.kept?.connection === lease.connection) lease.slot.kept = null
            lease.slot.epoch == lease.epoch
        }
        drop(lease.connection)
        return current
    }

    fun close(id: String) {
        val kept = synchronized(slots) {
            val slot = slots[id] ?: return
            slot.epoch++
            slot.idle?.cancel(false)
            slot.idle = null
            slot.kept.also { slot.kept = null }
        }
        kept?.let { drop(it.connection) }
    }

    private fun drop(connection: C) = worker.execute { runCatching { disconnect(connection) } }

    private fun closed() = IOException("Соединение закрыто")
}
