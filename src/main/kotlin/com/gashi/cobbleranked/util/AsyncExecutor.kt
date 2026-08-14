package com.gashi.cobbleranked.util

import com.gashi.cobbleranked.ServiceLocator

object AsyncExecutor {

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

        if (!latch.await(30, java.util.concurrent.TimeUnit.SECONDS)) {
            throw RuntimeException("Main thread execution timed out after 30 seconds")
        }
        exception?.let { throw it }
        @Suppress("UNCHECKED_CAST")
        return result as T
    }
}
