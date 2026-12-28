package io.github.pendenzlib.testing

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch

/**
 * Stands between the driver and the server at [host] and [port]. After [silenceConnections] the open
 * connections forward nothing more and stay open, as when a firewall drops them; new ones work.
 */
class SilencingProxy(
    private val host: String,
    private val port: Int,
) : AutoCloseable {
    private class ProxiedConnection(
        val client: Socket,
        val server: Socket,
    ) {
        @Volatile
        var isSilent = false
        val closed = CountDownLatch(1)
    }

    private val listener = ServerSocket(0, BACKLOG_SIZE, InetAddress.getLoopbackAddress())
    private val connections = CopyOnWriteArrayList<ProxiedConnection>()

    val localPort: Int get() = listener.localPort

    init {
        startDaemon {
            try {
                while (true) acceptConnection()
            } catch (_: IOException) {
                // Closed at the end of the test
            }
        }
    }

    fun silenceConnections() = connections.forEach { it.isSilent = true }

    override fun close() {
        listener.close()
        connections.forEach {
            it.closed.countDown()
            it.client.close()
            it.server.close()
        }
    }

    private fun acceptConnection() {
        val client = listener.accept()
        val connection = ProxiedConnection(client, Socket(host, port))
        connections += connection
        startDaemon {
            forwardBytes(connection, client.getInputStream(), connection.server.getOutputStream())
        }
        startDaemon {
            forwardBytes(connection, connection.server.getInputStream(), client.getOutputStream())
        }
    }

    private fun forwardBytes(
        connection: ProxiedConnection,
        source: InputStream,
        target: OutputStream,
    ) {
        val buffer = ByteArray(BUFFER_SIZE)
        try {
            while (true) {
                val length = source.read(buffer)
                // Neither the bytes nor the end of a silent connection arrive on the other side
                if (connection.isSilent) connection.closed.await()
                if (length < 0) break
                target.write(buffer, 0, length)
                target.flush()
            }
        } catch (_: IOException) {
            // One side has closed the connection
        }
        connection.client.close()
        connection.server.close()
    }

    private fun startDaemon(action: () -> Unit) = Thread(action).apply { isDaemon = true }.start()

    private companion object {
        const val BACKLOG_SIZE = 50
        const val BUFFER_SIZE = 8192
    }
}
