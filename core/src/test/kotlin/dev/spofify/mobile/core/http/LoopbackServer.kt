package dev.spofify.mobile.core.http

import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import javax.net.ServerSocketFactory
import okhttp3.mockwebserver.MockWebServer

// MockWebServer flushes headers and body separately. Don't make small bodies on a reused
// connection wait for a delayed ACK (~40 ms on Linux). Keep real sockets and client defaults.
internal fun loopbackServer() = MockWebServer().apply { serverSocketFactory = NoDelaySockets }

private object NoDelaySockets : ServerSocketFactory() {
    override fun createServerSocket(): ServerSocket = object : ServerSocket() {
        override fun accept(): Socket = super.accept().apply { tcpNoDelay = true }
    }

    override fun createServerSocket(port: Int) = createServerSocket(port, 0)
    override fun createServerSocket(port: Int, backlog: Int) = createServerSocket(port, backlog, null)
    override fun createServerSocket(port: Int, backlog: Int, address: InetAddress?) =
        createServerSocket().apply { bind(InetSocketAddress(address, port), backlog) }
}
