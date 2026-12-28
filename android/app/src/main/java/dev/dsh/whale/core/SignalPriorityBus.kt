package dev.dsh.whale.core

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.isActive

/**
 * Synchronous priority queue for one signal subscriber. Approvals/questions/UI cards/Gaps sit in
 * a control queue ahead of bounded bulk. Overflow appends one tail Gap and drops further bulk until
 * that Gap is drained, preserving bulk order relative to the eventual baseline pull.
 */
internal class PrioritySignalBuffer(private val bulkCapacity: Int = 512) {
    val critical = ArrayDeque<BridgeSignal>()
    val bulk = ArrayDeque<BridgeSignal>()
    var overflowGapQueued = false

    val totalSize: Int get() = critical.size + bulk.size

    fun push(signal: BridgeSignal): Boolean {
        if (isCriticalSignal(signal)) {
            critical.addLast(signal)
        } else {
            when {
                overflowGapQueued -> return true
                bulk.size < bulkCapacity -> bulk.addLast(signal)
                else -> {
                    overflowGapQueued = true
                    val seq = (signal as? BridgeSignal.Event)?.seq ?: 0L
                    bulk.addLast(BridgeSignal.Gap(expected = 0L, received = seq))
                }
            }
        }
        return true
    }

    fun poll(): BridgeSignal? {
        if (critical.isNotEmpty()) return critical.removeFirst()
        if (bulk.isNotEmpty()) {
            val next = bulk.removeFirst()
            if (next is BridgeSignal.Gap) overflowGapQueued = false
            return next
        }
        return null
    }

    companion object {
        fun isCriticalSignal(signal: BridgeSignal): Boolean = when (signal) {
            !is BridgeSignal.Event -> true
            else -> signal.topic in setOf("approval.request", "question.request", "ui.request") ||
                signal.topic.startsWith("approval.") || signal.topic.startsWith("question.")
        }
    }
}

/**
 * Per-collector priority flow for bridge signals. High-volume topics are bounded per subscriber
 * and never evict approvals or tear down the socket with close code 1013.
 */
internal class SignalPriorityBus(private val bulkCapacity: Int = 512) {
    private val lock = Any()
    private val subscribers = LinkedHashMap<PrioritySignalBuffer, Channel<Unit>>()

    val flow: Flow<BridgeSignal> = flow {
        val buffer = PrioritySignalBuffer(bulkCapacity)
        val wakeup = Channel<Unit>(Channel.CONFLATED)
        synchronized(lock) { subscribers[buffer] = wakeup }
        try {
            while (currentCoroutineContext().isActive) {
                val next = synchronized(lock) { buffer.poll() }
                if (next != null) emit(next) else wakeup.receive()
            }
        } finally {
            synchronized(lock) { subscribers.remove(buffer) }
            wakeup.cancel()
        }
    }

    fun tryEmit(signal: BridgeSignal): Boolean {
        val wakeups = synchronized(lock) {
            val active = ArrayList<Channel<Unit>>(subscribers.size)
            for ((buffer, channel) in subscribers) {
                buffer.push(signal)
                active.add(channel)
            }
            active
        }
        wakeups.forEach { it.trySend(Unit) }
        return true
    }
}
