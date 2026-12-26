package dev.code6x.otelagent.export

import java.util.concurrent.Executor

/** Keeps the CPU awake for a send. */
interface SendLock {
    /** Holds the lock for one minute at most, counted from now. */
    fun hold()
    fun release()
}

/**
 * Runs [send] on [executor]: one at a time, and at most one waits. One is enough: a send takes all
 * files that are in the queue when it starts.
 *
 * A send that somebody wants with the CPU awake holds [lock]. A later request does not hold it again,
 * or a receiver that answers slower than the interval would keep the CPU awake for ever. Only a file
 * that leaves the queue does ([fileDone]), so a long queue goes out in one go.
 */
class SendGate(private val executor: Executor, private val lock: SendLock, private val send: () -> Unit) {
    private var running = false
    private var waiting = false
    private var waitingAwake = false
    private var closed = false

    /** [lock] was taken for the send that runs. It may have ended since: it lasts a minute at most. */
    private var held = false

    @Synchronized
    fun request(awake: Boolean) {
        if (closed) return
        if (!running) return start(awake)
        waiting = true
        waitingAwake = waitingAwake || awake
        // The send that runs came without the lock, for example when the network came back.
        if (awake && !held) hold()
    }

    /** The send that runs is done with one file: the next one has its own minute. */
    @Synchronized
    fun fileDone() {
        if (held && !closed) hold()
    }

    /** No new send starts and the lock is free; a send on its way ends by itself. */
    @Synchronized
    fun close() {
        closed = true
        waiting = false
        free()
    }

    private fun start(awake: Boolean) {
        running = true
        if (awake) hold() else free()
        executor.execute {
            try {
                send()
            } finally {
                done()
            }
        }
    }

    @Synchronized
    private fun done() {
        running = false
        if (!waiting) return free()
        val awake = waitingAwake
        waiting = false
        waitingAwake = false
        start(awake)
    }

    private fun hold() {
        held = true
        lock.hold()
    }

    private fun free() {
        if (held) lock.release()
        held = false
    }
}
