package com.gashi.cobbleranked.util

import com.gashi.cobbleranked.ServiceLocator

/**
 * Utility for executing code on the main server thread.
 * Required for Arclight compatibility where Bukkit events must be triggered from main thread.
 */
object AsyncExecutor {

    /**
     * Execute a block of code on the main server thread.
     * If already on main thread, executes immediately.
     * If called before server is available, executes immediately (best effort).
     */
    fun runOnMainThread(block: () -> Unit) {
        val server = ServiceLocator.server
        if (server == null) {
            block()
            return
        }

        if (server.isOnThread) {
            block()
        } else {
            server.execute(block)
        }
    }

    /**
     * Execute a block on the main server thread and return the result.
     */
    fun <T> awaitOnMainThread(block: () -> T): T {
        val server = ServiceLocator.server
        if (server == null || server.isOnThread) {
            return block()
        }
        var result: T? = null
        var exception: Exception? = null
        val latch = java.util.concurrent.CountDownLatch(1)

        server.execute {
            try {
                result = block()
            } catch (e: Exception) {
                exception = e
            } finally {
                latch.countDown()
            }
        }

        latch.await()
        exception?.let { throw it }
        @Suppress("UNCHECKED_CAST")
        return result as T
    }
}
