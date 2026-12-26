package dev.dsh.whale.core

import android.net.Network
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketAddress
import javax.net.SocketFactory
import okhttp3.OkHttpClient

const val ROUTE_SOCKET_CONNECT_TIMEOUT_MS: Int = 8_000

class RouteSocketFactory @JvmOverloads constructor(
    private val network: Network? = null,
    private val localAddress: InetAddress? = null,
    private val localPort: Int = 0,
    private val delegate: SocketFactory? = null,
    private val connectTimeoutMs: Int = ROUTE_SOCKET_CONNECT_TIMEOUT_MS,
) : SocketFactory() {
    init {
        require(localPort in 0..65_535) { "localPort must be in 0..65535" }
        require(connectTimeoutMs >= 0) { "connectTimeoutMs must be >= 0" }
    }

    fun okHttpClientBuilder(base: OkHttpClient = OkHttpClient.Builder().build()): OkHttpClient.Builder =
        base.newBuilder().socketFactory(this)

    fun createBoundSocket(remote: SocketAddress, timeoutMs: Int = connectTimeoutMs): Socket {
        require(timeoutMs >= 0) { "timeoutMs must be >= 0" }
        val socket = openUnconnectedSocket(localAddress, localPort)
        return try {
            socket.connect(remote, timeoutMs)
            socket
        } catch (failure: Throwable) {
            closeQuietly(socket)
            throw failure
        }
    }

    override fun createSocket(): Socket = openUnconnectedSocket(localAddress, localPort)

    override fun createSocket(host: String, port: Int): Socket =
        connectTo(InetSocketAddress(host, port), localAddress, localPort)

    override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
        connectTo(InetSocketAddress(host, port), localHost, localPort)

    override fun createSocket(host: InetAddress, port: Int): Socket =
        connectTo(InetSocketAddress(host, port), localAddress, localPort)

    override fun createSocket(
        address: InetAddress,
        port: Int,
        localAddress: InetAddress,
        localPort: Int,
    ): Socket = connectTo(InetSocketAddress(address, port), localAddress, localPort)

    private fun connectTo(remote: SocketAddress, bindAddress: InetAddress?, bindPort: Int): Socket {
        require(bindPort in 0..65_535) { "localPort must be in 0..65535" }
        val socket = openUnconnectedSocket(bindAddress, bindPort)
        return try {
            socket.connect(remote, connectTimeoutMs)
            socket
        } catch (failure: Throwable) {
            closeQuietly(socket)
            throw failure
        }
    }

    private fun openUnconnectedSocket(bindAddress: InetAddress?, bindPort: Int): Socket {
        val networkFactory = if (delegate == null && network != null) {
            runCatching { network?.socketFactory }.getOrNull()
        } else {
            null
        }
        val socket = try {
            (networkFactory ?: delegate ?: SocketFactory.getDefault()).createSocket()
        } catch (failure: Throwable) {
            throw asIOException(failure, "createSocket failed")
        }
        if (socket.isClosed) throw IOException("SocketFactory returned a closed socket")
        try {
            if (socket.isConnected) {
                throw IOException("SocketFactory returned an already connected socket")
            }
            if (network != null && networkFactory == null) {
                network.bindSocket(socket)
            }
            if (!socket.isBound && (bindAddress != null || bindPort != 0)) {
                socket.bind(InetSocketAddress(bindAddress, bindPort))
            }
            runCatching { socket.tcpNoDelay = true }
            return socket
        } catch (failure: Throwable) {
            closeQuietly(socket)
            throw asIOException(failure, "route socket setup failed")
        }
    }

    private fun asIOException(failure: Throwable, message: String): IOException =
        failure as? IOException ?: IOException(message, failure)

    private fun closeQuietly(socket: Socket) {
        runCatching { socket.close() }
    }
}
