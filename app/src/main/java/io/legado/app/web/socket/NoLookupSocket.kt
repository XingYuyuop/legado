package io.legado.app.web.socket

import fi.iki.elonen.NanoHTTPD
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketAddress

/**
 * 委托Socket: 所有操作转发给真实socket,
 * getInetAddress()返回带字面量host名的InetAddress,
 * 使NanoHTTPD的HTTPSession对非环回客户端调用getHostName()时
 * 直接得到IP字符串, 跳过阻塞数秒的反向DNS查询(局域网IP的PTR查询超时约3s,
 * 是web页面首次加载缓慢的根源; 连接复用不走此路径)
 */
internal class NoLookupSocket(private val real: Socket) : Socket() {

    private val noLookupAddress: InetAddress by lazy {
        runCatching {
            InetAddress.getByAddress(real.inetAddress.hostAddress, real.inetAddress.address)
        }.getOrElse { real.inetAddress }
    }

    override fun getInetAddress(): InetAddress = noLookupAddress

    override fun getInputStream() = real.getInputStream()

    override fun getOutputStream() = real.getOutputStream()

    override fun close() = real.close()

    override fun isClosed() = real.isClosed

    override fun isConnected() = real.isConnected

    override fun isBound() = real.isBound

    override fun isInputShutdown() = real.isInputShutdown

    override fun isOutputShutdown() = real.isOutputShutdown

    override fun shutdownInput() = real.shutdownInput()

    override fun shutdownOutput() = real.shutdownOutput()

    override fun getSoTimeout() = real.soTimeout

    override fun setSoTimeout(timeout: Int) {
        real.soTimeout = timeout
    }

    override fun getSoLinger(): Int = real.soLinger

    override fun setSoLinger(on: Boolean, linger: Int) {
        real.setSoLinger(on, linger)
    }

    override fun getTcpNoDelay() = real.tcpNoDelay

    override fun setTcpNoDelay(on: Boolean) {
        real.tcpNoDelay = on
    }

    override fun getKeepAlive() = real.keepAlive

    override fun setKeepAlive(on: Boolean) {
        real.keepAlive = on
    }

    override fun getReuseAddress() = real.reuseAddress

    override fun setReuseAddress(on: Boolean) {
        real.reuseAddress = on
    }

    override fun getOOBInline() = real.oobInline

    override fun setOOBInline(on: Boolean) {
        real.oobInline = on
    }

    override fun getTrafficClass() = real.trafficClass

    override fun setTrafficClass(tc: Int) {
        real.trafficClass = tc
    }

    override fun getReceiveBufferSize() = real.receiveBufferSize

    override fun setReceiveBufferSize(size: Int) {
        real.receiveBufferSize = size
    }

    override fun getSendBufferSize() = real.sendBufferSize

    override fun setSendBufferSize(size: Int) {
        real.sendBufferSize = size
    }

    override fun getLocalAddress(): InetAddress = real.localAddress

    override fun getLocalPort() = real.localPort

    override fun getLocalSocketAddress(): SocketAddress = real.localSocketAddress

    override fun getPort() = real.port

    override fun getRemoteSocketAddress(): SocketAddress = real.remoteSocketAddress

    override fun sendUrgentData(data: Int) = real.sendUrgentData(data)

    override fun toString(): String = real.toString()
}

/**
 * ServerSocket工厂: accept时包装为NoLookupSocket, 屏蔽NanoHTTPD的反向DNS查询
 */
internal fun noLookupServerSocketFactory(): NanoHTTPD.ServerSocketFactory {
    return NanoHTTPD.ServerSocketFactory {
        object : ServerSocket() {
            override fun accept(): Socket {
                return NoLookupSocket(super.accept())
            }
        }
    }
}
