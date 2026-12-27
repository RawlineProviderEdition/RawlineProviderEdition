package app.rawline.mobile.deploy

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class SharedConnectionsTest {
    private class Connection { val closed = CountDownLatch(1); val open get() = closed.count > 0 }

    private fun connections(idleMs: Long = 60_000) = SharedConnections<Connection>(idleMs, { it.open }, { it.closed.countDown() })
    private fun Connection.awaitClosed() = assertTrue(closed.await(5, TimeUnit.SECONDS))

    @Test fun keepsOneConnectionUntilItIsIdle() {
        val shared = connections(idleMs = 300)
        val first = shared.open("a", "x") { Connection() }
        shared.release(first)
        val second = shared.open("a", "x") { error("a second login") }
        assertSame(first.connection, second.connection)
        Thread.sleep(700)
        assertTrue("closed while in use", second.connection.open)
        shared.release(second)
        second.connection.awaitClosed()
    }

    @Test fun changedLoginReplacesTheConnection() {
        val shared = connections()
        val first = shared.open("a", "x") { Connection() }
        val second = shared.open("a", "y") { Connection() }
        assertFalse(second.reused)
        first.connection.awaitClosed()
        assertTrue(second.connection.open)
    }

    @Test fun closingWhileConnectingNeitherWaitsNorKeepsTheConnection() {
        val shared = connections()
        val connecting = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val late = Connection()
        var failure: Throwable? = null
        val call = thread {
            failure = runCatching { shared.open("a", "x") { connecting.countDown(); finish.await(); late } }.exceptionOrNull()
        }
        assertTrue(connecting.await(5, TimeUnit.SECONDS))
        val closing = thread { shared.close("a") }
        closing.join(2_000)
        assertFalse("close waited for the connection", closing.isAlive)
        finish.countDown()
        call.join(5_000)
        assertTrue(failure is IOException)
        late.awaitClosed()
        val next = shared.open("a", "x") { Connection() }
        assertTrue(next.connection.open)
    }

    @Test fun deadConnectionIsReplacedOnlyWhileItsScreenIsOpen() {
        val shared = connections()
        val first = shared.open("a", "x") { Connection() }
        assertTrue(shared.replace(first))
        shared.release(first)
        val second = shared.open("a", "x", first.epoch) { Connection() }
        shared.close("a")
        assertFalse(shared.replace(second))
        shared.release(second)
        val failure = runCatching { shared.open("a", "x", second.epoch) { error("a login after the screen closed") } }.exceptionOrNull()
        assertEquals(IOException::class.java, failure?.javaClass)
    }
}
