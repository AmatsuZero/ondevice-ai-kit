package io.ondeviceai.demo

import android.content.Context
import android.content.pm.ApplicationInfo
import android.util.Log
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class AndroidWalkieLink(private val context: Context) : WalkieLinkPort {

    lateinit var controller: WalkieController

    private fun logDiagnostic(message: String) {
        if ((context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
            Log.d(DIAGNOSTIC_TAG, "Walkie $message")
        }
    }

    private fun addressFamily(address: InetAddress): String =
        if (address is Inet4Address) "IPv4" else "IPv6"

    private val mainHandler = Handler(Looper.getMainLooper())
    private val connectivityManager =
        context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val nsdManager =
        context.getSystemService(Context.NSD_SERVICE) as NsdManager

    private val ioExecutor = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "WalkieLink-IO").apply { isDaemon = true }
    }
    private val resolveExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "WalkieLink-Resolve").apply { isDaemon = true }
    }

    private val stateLock = Any()
    private val activeGeneration = AtomicLong(0L)
    private val nextEpoch = AtomicLong(1L)
    private val pendingHandshakes = AtomicInteger(0)

    @Volatile
    private var isStarted = false

    @Volatile
    private var selfId: String? = null

    @Volatile
    private var registeredServiceName: String? = null

    @Volatile
    private var activeWifi: WifiEndpoint? = null

    private var serverSocket: ServerSocket? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var registrationListener: NsdManager.RegistrationListener? = null
    private var discoveryListener: NsdManager.DiscoveryListener? = null

    private val discoveredPeers = ConcurrentHashMap<String, NsdServiceInfo>()
    private val connections = ConcurrentHashMap<Long, Connection>()

    private val callbackLock = Object()
    private val callbackQueue = ArrayDeque<Pair<Long, () -> Unit>>()
    private var callbackDrainScheduled = false

    override fun start(selfId: String) {
        require(isCanonicalUuid(selfId)) { "selfId must be a canonical 36-char lowercase UUID" }
        val gen: Long
        synchronized(stateLock) {
            teardownLocked()
            gen = activeGeneration.incrementAndGet()
            this.selfId = selfId
            isStarted = true
            registerNetworkCallbackLocked(gen)
            val wifi = findActiveWifi()
            if (wifi != null) {
                startTransportLocked(gen, selfId, wifi)
            } else {
                enqueueCallback(gen, isControl = true) {
                    controller.linkFailed("No active WiFi network")
                }
            }
        }
    }

    override fun connect(peerId: String) {
        if (!isCanonicalUuid(peerId)) {
            val gen = activeGeneration.get()
            if (isStarted) {
                enqueueCallback(gen, isControl = true) {
                    controller.linkFailed("Invalid peer ID")
                }
            }
            return
        }
        val gen: Long
        val localSelfId: String
        val serviceInfo: NsdServiceInfo?
        val wifi: WifiEndpoint?
        synchronized(stateLock) {
            if (!isStarted) return
            gen = activeGeneration.get()
            localSelfId = selfId ?: return
            serviceInfo = discoveredPeers[peerId]
            wifi = activeWifi ?: findActiveWifi()
        }
        if (wifi == null) {
            enqueueCallback(gen, isControl = true) {
                controller.linkFailed("No active WiFi network")
            }
            return
        }
        if (serviceInfo == null) {
            enqueueCallback(gen, isControl = true) {
                controller.linkFailed("Peer not available")
            }
            return
        }
        if (pendingHandshakes.get() >= MAX_PENDING_HANDSHAKES ||
            connections.size >= MAX_TOTAL_CONNECTIONS
        ) {
            enqueueCallback(gen, isControl = true) {
                controller.linkFailed("Too many pending connections")
            }
            return
        }

        logDiagnostic("invite resolving peer")
        resolveExecutor.execute {
            if (!isGenerationActive(gen)) return@execute
            val resolved = resolveServiceBlocking(gen, serviceInfo)
            if (!isGenerationActive(gen)) return@execute
            if (resolved == null) {
                enqueueCallback(gen, isControl = true) {
                    controller.linkFailed("Failed to resolve peer")
                }
                return@execute
            }
            val resolvedHosts = if (Build.VERSION.SDK_INT >= 34) {
                resolved.hostAddresses.ifEmpty { listOfNotNull(resolved.host) }
            } else {
                listOfNotNull(resolved.host)
            }
            val host = selectOnLinkAddress(resolvedHosts, wifi.network)
            logDiagnostic(
                "resolve candidates families=${resolvedHosts.map(::addressFamily).distinct().joinToString(",")} " +
                    "selected=${host?.let(::addressFamily) ?: "none"} onLink=${host != null}"
            )
            val port = resolved.port
            if (port <= 0) {
                enqueueCallback(gen, isControl = true) {
                    controller.linkFailed("Resolved peer has no valid port")
                }
                return@execute
            }
            if (host == null) {
                enqueueCallback(gen, isControl = true) {
                    controller.linkFailed("未找到当前 Wi-Fi 子网内的对端地址，无法建立直连")
                }
                return@execute
            }
            ioExecutor.execute {
                connectOutbound(gen, localSelfId, peerId, wifi, host, port)
            }
        }
    }

    override fun send(epoch: Long, bytes: ByteArray) {
        if (!isStarted) return
        val conn = connections[epoch] ?: return
        if (conn.generation != activeGeneration.get()) return
        if (!conn.enqueueWrite(bytes.copyOf())) {
            closeConnectionWithError(conn, "Write backlog overflow", notifyController = true)
        }
    }

    override fun close(epoch: Long) {
        val conn = connections.remove(epoch) ?: return
        conn.close(locallyInitiated = true)
    }

    override fun stop() {
        synchronized(stateLock) {
            teardownLocked()
        }
    }

    private fun teardownLocked() {
        isStarted = false
        activeGeneration.incrementAndGet()
        selfId = null
        registeredServiceName = null
        activeWifi = null

        synchronized(callbackLock) {
            callbackQueue.clear()
            callbackLock.notifyAll()
        }

        unregisterNetworkCallbackLocked()
        stopNsdLocked()
        closeServerSocketLocked()
        discoveredPeers.clear()

        val snapshot = connections.values.toList()
        connections.clear()
        for (conn in snapshot) {
            conn.close(locallyInitiated = true)
        }
        pendingHandshakes.set(0)
    }

    private fun startTransportLocked(gen: Long, localSelfId: String, wifi: WifiEndpoint) {
        activeWifi = wifi
        val instanceName = buildServiceInstanceName(localSelfId, resolveDisplayName())
        ioExecutor.execute {
            if (!isGenerationActive(gen)) return@execute
            val server: ServerSocket
            try {
                server = ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(wifi.address, 0), SERVER_BACKLOG)
                }
            } catch (e: IOException) {
                if (isGenerationActive(gen)) {
                    enqueueCallback(gen, isControl = true) {
                        controller.linkFailed("Failed to bind WiFi listener: ${e.message ?: "IO error"}")
                    }
                }
                return@execute
            }

            val listenPort = server.localPort
            val shouldStart: Boolean
            synchronized(stateLock) {
                if (!isGenerationActive(gen)) {
                    shouldStart = false
                } else {
                    closeServerSocketLocked()
                    serverSocket = server
                    startNsdLocked(gen, instanceName, listenPort)
                    shouldStart = true
                }
            }
            if (!shouldStart) {
                try { server.close() } catch (_: IOException) {}
                return@execute
            }

            acceptLoop(gen, localSelfId, server)
        }
    }

    private fun acceptLoop(gen: Long, localSelfId: String, server: ServerSocket) {
        while (isGenerationActive(gen) && !server.isClosed) {
            val socket = try {
                server.accept()
            } catch (_: IOException) {
                break
            }
            if (!isGenerationActive(gen)) {
                closeQuietly(socket)
                break
            }
            if (pendingHandshakes.get() >= MAX_PENDING_HANDSHAKES ||
                connections.size >= MAX_TOTAL_CONNECTIONS
            ) {
                closeQuietly(socket)
                continue
            }
            ioExecutor.execute {
                handleInboundSocket(gen, localSelfId, socket)
            }
        }
    }

    private fun handleInboundSocket(gen: Long, localSelfId: String, socket: Socket) {
        if (!isGenerationActive(gen)) {
            closeQuietly(socket)
            return
        }
        if (pendingHandshakes.incrementAndGet() > MAX_PENDING_HANDSHAKES) {
            pendingHandshakes.decrementAndGet()
            closeQuietly(socket)
            return
        }
        val epoch = nextEpoch.getAndIncrement()
        val conn = Connection(epoch, gen, socket, outbound = false)
        if (connections.size >= MAX_TOTAL_CONNECTIONS) {
            pendingHandshakes.decrementAndGet()
            conn.close(locallyInitiated = true)
            return
        }
        connections[epoch] = conn
        try {
            socket.tcpNoDelay = true
            socket.soTimeout = HANDSHAKE_TIMEOUT_MS
            val out = socket.getOutputStream()
            out.write(localSelfId.toByteArray(Charsets.US_ASCII))
            out.flush()

            val remoteBytes = readExact(socket.getInputStream(), UUID_LEN)
            val remoteId = String(remoteBytes, Charsets.US_ASCII)
            if (!isCanonicalUuid(remoteId) || remoteId == localSelfId) {
                throw IOException("Invalid remote peer UUID")
            }
            socket.soTimeout = 0
            if (!isGenerationActive(gen) || conn.isClosed()) {
                connections.remove(epoch)
                conn.close(locallyInitiated = true)
                return
            }
            conn.remotePeerId = remoteId
            conn.markOpened()
            pendingHandshakes.decrementAndGet()
            enqueueCallback(gen, isControl = true) {
                logDiagnostic("controller.opened delivered direction=inbound")
                controller.opened(remoteId, epoch, false)
            }
            runConnectionIo(conn, remoteId)
        } catch (e: Exception) {
            logDiagnostic(
                "closed class=${e.javaClass.simpleName} detail=${e.message ?: "error"} where=inbound-handshake"
            )
            if (!conn.wasOpened()) {
                pendingHandshakes.decrementAndGet()
            }
            connections.remove(epoch)
            if (conn.wasOpened() && isGenerationActive(gen) && !conn.locallyClosed.get()) {
                enqueueCallback(gen, isControl = true) {
                    controller.closed(epoch, "Connection closed")
                }
            }
            conn.close(locallyInitiated = true)
        }
    }

    private fun connectOutbound(
        gen: Long,
        localSelfId: String,
        expectedPeerId: String,
        wifi: WifiEndpoint,
        host: InetAddress,
        port: Int
    ) {
        if (!isGenerationActive(gen)) return
        if (pendingHandshakes.incrementAndGet() > MAX_PENDING_HANDSHAKES) {
            pendingHandshakes.decrementAndGet()
            enqueueCallback(gen, isControl = true) {
                controller.linkFailed("Too many pending connections")
            }
            return
        }
        val socket = try {
            Socket()
        } catch (e: IOException) {
            pendingHandshakes.decrementAndGet()
            if (isGenerationActive(gen)) {
                enqueueCallback(gen, isControl = true) {
                    controller.linkFailed("Failed to create WiFi socket: ${e.message ?: "IO error"}")
                }
            }
            return
        }

        val epoch = nextEpoch.getAndIncrement()
        val conn = Connection(epoch, gen, socket, outbound = true)
        if (connections.size >= MAX_TOTAL_CONNECTIONS) {
            pendingHandshakes.decrementAndGet()
            conn.close(locallyInitiated = true)
            if (isGenerationActive(gen)) {
                enqueueCallback(gen, isControl = true) {
                    controller.linkFailed("Too many active connections")
                }
            }
            return
        }
        connections[epoch] = conn

        try {
            socket.tcpNoDelay = true
            socket.soTimeout = HANDSHAKE_TIMEOUT_MS
            logDiagnostic("TCP connect attempting peerFamily=${addressFamily(host)}")
            socket.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
            val verifiedWifi = isVerifiedWifiSocket(gen, wifi, socket, host)
            logDiagnostic(
                "TCP connected localFamily=${addressFamily(socket.localAddress)} " +
                    "peerFamily=${addressFamily(host)} onLinkVerified=$verifiedWifi"
            )
            if (!verifiedWifi) {
                throw IOException("Wi-Fi 直连校验失败：连接未使用当前 Wi-Fi 网络地址")
            }

            val out = socket.getOutputStream()
            out.write(localSelfId.toByteArray(Charsets.US_ASCII))
            out.flush()
            logDiagnostic("HELLO sent")

            val remoteBytes = readExact(socket.getInputStream(), UUID_LEN)
            val remoteId = String(remoteBytes, Charsets.US_ASCII)
            if (!isCanonicalUuid(remoteId) || remoteId != expectedPeerId) {
                throw IOException("Peer identity mismatch")
            }
            logDiagnostic("remote ID validated")
            socket.soTimeout = 0
            if (!isGenerationActive(gen) || conn.isClosed()) {
                connections.remove(epoch)
                conn.close(locallyInitiated = true)
                return
            }
            conn.remotePeerId = remoteId
            conn.markOpened()
            pendingHandshakes.decrementAndGet()
            enqueueCallback(gen, isControl = true) {
                logDiagnostic("controller.opened delivered direction=outbound")
                controller.opened(remoteId, epoch, true)
            }
            runConnectionIo(conn, remoteId)
        } catch (e: Exception) {
            logDiagnostic(
                "TCP failure class=${e.javaClass.simpleName} detail=${e.message ?: "error"} where=outbound"
            )
            if (!conn.wasOpened()) {
                pendingHandshakes.decrementAndGet()
                connections.remove(epoch)
                conn.close(locallyInitiated = true)
                if (isGenerationActive(gen)) {
                    enqueueCallback(gen, isControl = true) {
                        controller.linkFailed("Wi-Fi 直连失败（系统路由或 VPN 策略可能阻止直连）。可尝试由对方发起邀请，本机点接受。原始错误：${e.message ?: "IO error"}")
                    }
                }
            } else {
                connections.remove(epoch)
                val notify = isGenerationActive(gen) && !conn.locallyClosed.get()
                conn.close(locallyInitiated = true)
                if (notify) {
                    enqueueCallback(gen, isControl = true) {
                        controller.closed(epoch, "Connection closed")
                    }
                }
            }
        }
    }

    private fun runConnectionIo(conn: Connection, remoteId: String) {
        ioExecutor.execute {
            writerLoop(conn)
        }
        readerLoop(conn, remoteId)
    }

    private fun writerLoop(conn: Connection) {
        try {
            val out = conn.socket.getOutputStream()
            while (isGenerationActive(conn.generation) && !conn.isClosed()) {
                val frame = conn.pollWrite() ?: break
                out.write(frame)
                out.flush()
            }
        } catch (e: IOException) {
            closeConnectionWithError(
                conn,
                e.message ?: "Write failed",
                notifyController = !conn.locallyClosed.get()
            )
        }
    }

    private fun readerLoop(conn: Connection, remoteId: String) {
        val buffer = ByteArray(READ_BUFFER_SIZE)
        try {
            val input = conn.socket.getInputStream()
            while (isGenerationActive(conn.generation) && !conn.isClosed()) {
                val n = input.read(buffer)
                if (n < 0) {
                    closeConnectionWithError(
                        conn,
                        "Peer closed",
                        notifyController = !conn.locallyClosed.get()
                    )
                    return
                }
                if (n > 0) {
                    val chunk = buffer.copyOf(n)
                    enqueueCallback(conn.generation, isControl = false, conn = conn) {
                        controller.bytes(remoteId, conn.epoch, chunk)
                    }
                }
            }
        } catch (e: IOException) {
            closeConnectionWithError(
                conn,
                e.message ?: "Read failed",
                notifyController = !conn.locallyClosed.get()
            )
        }
    }

    private fun closeConnectionWithError(
        conn: Connection,
        reason: String,
        notifyController: Boolean
    ) {
        val removed = connections.remove(conn.epoch) != null
        val shouldNotify = notifyController && conn.markClosedNotified() && isGenerationActive(conn.generation)
        conn.close(locallyInitiated = false)
        if ((removed || shouldNotify) && shouldNotify) {
            enqueueCallback(conn.generation, isControl = true) {
                controller.closed(conn.epoch, reason)
            }
        }
    }

    private fun startNsdLocked(gen: Long, instanceName: String, listenPort: Int) {
        stopNsdLocked()

        val regListener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(serviceInfo: NsdServiceInfo) {
                if (isGenerationActive(gen)) {
                    registeredServiceName = serviceInfo.serviceName
                }
            }

            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                if (isGenerationActive(gen)) {
                    enqueueCallback(gen, isControl = true) {
                        controller.linkFailed("NSD registration failed ($errorCode)")
                    }
                }
            }

            override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) = Unit
            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = Unit
        }

        val discListener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) = Unit

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (!isGenerationActive(gen)) return
                if (!serviceInfo.serviceType.contains("_odai-walkie._tcp")) return
                val parsed = parsePeerInstance(serviceInfo.serviceName) ?: return
                if (parsed.first == selfId || serviceInfo.serviceName == registeredServiceName) return
                discoveredPeers[parsed.first] = serviceInfo
                enqueueCallback(gen, isControl = true) {
                    controller.peerFound(parsed.first, parsed.second)
                }
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                if (!isGenerationActive(gen)) return
                val parsed = parsePeerInstance(serviceInfo.serviceName) ?: return
                if (discoveredPeers.remove(parsed.first) != null) {
                    enqueueCallback(gen, isControl = true) {
                        controller.peerLost(parsed.first)
                    }
                }
            }

            override fun onDiscoveryStopped(serviceType: String) = Unit

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                if (isGenerationActive(gen)) {
                    enqueueCallback(gen, isControl = true) {
                        controller.linkFailed("NSD discovery failed ($errorCode)")
                    }
                }
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
        }

        registrationListener = regListener
        discoveryListener = discListener

        val serviceInfo = NsdServiceInfo().apply {
            serviceName = instanceName
            serviceType = SERVICE_TYPE
            port = listenPort
        }
        try {
            nsdManager.registerService(serviceInfo, NsdManager.PROTOCOL_DNS_SD, regListener)
        } catch (e: Exception) {
            enqueueCallback(gen, isControl = true) {
                controller.linkFailed("NSD register error: ${e.message ?: "error"}")
            }
        }
        try {
            nsdManager.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, discListener)
        } catch (e: Exception) {
            enqueueCallback(gen, isControl = true) {
                controller.linkFailed("NSD discover error: ${e.message ?: "error"}")
            }
        }
    }

    private fun stopNsdLocked() {
        registrationListener?.let { listener ->
            try {
                nsdManager.unregisterService(listener)
            } catch (_: Exception) {
            }
        }
        registrationListener = null

        discoveryListener?.let { listener ->
            try {
                nsdManager.stopServiceDiscovery(listener)
            } catch (_: Exception) {
            }
        }
        discoveryListener = null
    }

    @Suppress("DEPRECATION")
    private fun resolveServiceBlocking(gen: Long, serviceInfo: NsdServiceInfo): NsdServiceInfo? {
        val latch = CountDownLatch(1)
        var result: NsdServiceInfo? = null
        val listener = object : NsdManager.ResolveListener {
            override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {
                latch.countDown()
            }

            override fun onServiceResolved(info: NsdServiceInfo) {
                result = info
                latch.countDown()
            }
        }
        return try {
            nsdManager.resolveService(serviceInfo, listener)
            latch.await(RESOLVE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            if (isGenerationActive(gen)) result else null
        } catch (_: Exception) {
            null
        }
    }

    private fun registerNetworkCallbackLocked(gen: Long) {
        unregisterNetworkCallbackLocked()
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .build()
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                handleWifiChanged(gen)
            }

            override fun onLinkPropertiesChanged(network: Network, linkProperties: android.net.LinkProperties) {
                handleWifiChanged(gen)
            }

            override fun onLost(network: Network) {
                handleWifiLost(gen, network)
            }
        }
        networkCallback = callback
        try {
            connectivityManager.registerNetworkCallback(request, callback)
        } catch (e: Exception) {
            enqueueCallback(gen, isControl = true) {
                controller.linkFailed("Network monitor error: ${e.message ?: "error"}")
            }
        }
    }

    private fun unregisterNetworkCallbackLocked() {
        networkCallback?.let { cb ->
            try {
                connectivityManager.unregisterNetworkCallback(cb)
            } catch (_: Exception) {
            }
        }
        networkCallback = null
    }

    private fun handleWifiChanged(gen: Long) {
        synchronized(stateLock) {
            if (!isGenerationActive(gen)) return
            val localSelfId = selfId ?: return
            val wifi = findActiveWifi() ?: return
            val current = activeWifi
            if (current != null && current.network == wifi.network && current.address == wifi.address) {
                return
            }
            val nextGen = if (current == null) gen else retireWifiSessionLocked("WiFi network changed")
            startTransportLocked(nextGen, localSelfId, wifi)
        }
    }

    private fun handleWifiLost(gen: Long, lostNetwork: Network) {
        synchronized(stateLock) {
            if (!isGenerationActive(gen)) return
            val current = activeWifi ?: return
            if (current.network != lostNetwork) return
            val replacement = findActiveWifi()
            if (replacement != null &&
                replacement.network == current.network &&
                replacement.address == current.address
            ) return
            val localSelfId = selfId
            val nextGen = retireWifiSessionLocked(
                if (replacement == null) "WiFi network lost" else "WiFi network changed"
            )
            if (replacement != null && localSelfId != null) {
                startTransportLocked(nextGen, localSelfId, replacement)
            }
        }
    }

    private fun retireWifiSessionLocked(reason: String): Long {
        val nextGen = activeGeneration.incrementAndGet()
        unregisterNetworkCallbackLocked()
        stopNsdLocked()
        closeServerSocketLocked()
        activeWifi = null

        val lostPeerIds = discoveredPeers.keys.toList()
        discoveredPeers.clear()
        val oldConnections = connections.values.toList()
        connections.clear()
        for (peerId in lostPeerIds) {
            enqueueCallback(nextGen, isControl = true) {
                controller.peerLost(peerId)
            }
        }
        for (conn in oldConnections) {
            val notify = conn.wasOpened() && conn.markClosedNotified() && !conn.locallyClosed.get()
            conn.close(locallyInitiated = false)
            if (notify) {
                enqueueCallback(nextGen, isControl = true) {
                    controller.closed(conn.epoch, reason)
                }
            }
        }
        enqueueCallback(nextGen, isControl = true) {
            controller.linkFailed(reason)
        }
        registerNetworkCallbackLocked(nextGen)
        return nextGen
    }

    @Suppress("DEPRECATION")
    private fun findActiveWifi(): WifiEndpoint? {
        val networks = connectivityManager.allNetworks
        for (network in networks) {
            val caps = connectivityManager.getNetworkCapabilities(network) ?: continue
            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            ) continue
            val linkProps = connectivityManager.getLinkProperties(network) ?: continue
            val v4 = linkProps.linkAddresses
                .map { it.address }
                .firstOrNull { !it.isLoopbackAddress && it is Inet4Address }
            if (v4 != null) return WifiEndpoint(network, v4)
            val v6 = linkProps.linkAddresses
                .map { it.address }
                .firstOrNull { !it.isLoopbackAddress }
            if (v6 != null) return WifiEndpoint(network, v6)
        }
        return null
    }

    private fun selectOnLinkAddress(
        addresses: List<InetAddress>,
        network: Network
    ): InetAddress? {
        val capabilities = connectivityManager.getNetworkCapabilities(network) ?: return null
        if (!capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        ) return null
        val linkProperties = connectivityManager.getLinkProperties(network) ?: return null
        return addresses
            .distinctBy { it.hostAddress }
            .sortedBy { if (it is Inet4Address) 0 else 1 }
            .firstOrNull { isOnLinkAddress(it, linkProperties) }
    }

    private fun isVerifiedWifiSocket(
        gen: Long,
        wifi: WifiEndpoint,
        socket: Socket,
        peerAddress: InetAddress
    ): Boolean {
        synchronized(stateLock) {
            if (!isGenerationActive(gen) || activeWifi?.network != wifi.network) return false
        }
        val capabilities = connectivityManager.getNetworkCapabilities(wifi.network) ?: return false
        if (!capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        ) return false
        val linkProperties = connectivityManager.getLinkProperties(wifi.network) ?: return false
        val localAddress = socket.localAddress
        return linkProperties.linkAddresses.any {
            it.address == localAddress && isUsableAddress(localAddress) &&
                !isIpv4Broadcast(localAddress, it)
        } && isOnLinkAddress(peerAddress, linkProperties)
    }

    private fun isOnLinkAddress(
        address: InetAddress,
        linkProperties: android.net.LinkProperties
    ): Boolean {
        if (!isUsableAddress(address)) return false
        val hasDirectPrefixRoute = linkProperties.routes.any { route ->
            val destination = route.destination
            destination.prefixLength > 0 &&
                route.gateway?.isAnyLocalAddress != false &&
                isInPrefix(address, destination.address, destination.prefixLength)
        }
        if (!hasDirectPrefixRoute) return false
        return linkProperties.linkAddresses.any { linkAddress ->
            linkAddress.prefixLength > 0 &&
                isInPrefix(address, linkAddress.address, linkAddress.prefixLength) &&
                !isIpv4Broadcast(address, linkAddress)
        }
    }

    private fun isUsableAddress(address: InetAddress): Boolean =
        !address.isAnyLocalAddress && !address.isLoopbackAddress && !address.isMulticastAddress

    private fun isInPrefix(
        address: InetAddress,
        prefixAddress: InetAddress,
        prefixLength: Int
    ): Boolean {
        val addressBytes = address.address
        val prefixBytes = prefixAddress.address
        val bitCount = addressBytes.size * 8
        if (addressBytes.size != prefixBytes.size || prefixLength !in 1..bitCount) return false
        val fullBytes = prefixLength / 8
        for (i in 0 until fullBytes) {
            if (addressBytes[i] != prefixBytes[i]) return false
        }
        val remainingBits = prefixLength % 8
        if (remainingBits == 0) return true
        val mask = (0xff shl (8 - remainingBits)) and 0xff
        return (addressBytes[fullBytes].toInt() and mask) ==
            (prefixBytes[fullBytes].toInt() and mask)
    }

    private fun isIpv4Broadcast(
        address: InetAddress,
        linkAddress: android.net.LinkAddress
    ): Boolean {
        val target = address as? Inet4Address ?: return false
        val local = linkAddress.address as? Inet4Address ?: return false
        fun value(ip: Inet4Address): Long = ip.address.fold(0L) { result, byte ->
            (result shl 8) or (byte.toLong() and 0xffL)
        }
        val targetValue = value(target)
        if (targetValue == 0xffffffffL) return true
        val prefixLength = linkAddress.prefixLength
        if (prefixLength !in 0..30) return false
        val mask = (0xffffffffL shl (32 - prefixLength)) and 0xffffffffL
        val broadcast = (value(local) and mask) or (0xffffffffL xor mask)
        return targetValue == broadcast
    }

    private fun closeServerSocketLocked() {
        serverSocket?.let { server ->
            try {
                server.close()
            } catch (_: IOException) {
            }
        }
        serverSocket = null
    }

    private fun enqueueCallback(
        gen: Long,
        isControl: Boolean,
        conn: Connection? = null,
        block: () -> Unit
    ) {
        synchronized(callbackLock) {
            if (!isControl) {
                while (callbackQueue.size >= MAX_CALLBACK_QUEUE_ITEMS &&
                    isGenerationActive(gen) &&
                    (conn == null || !conn.isClosed())
                ) {
                    try {
                        callbackLock.wait(50L)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return
                    }
                }
                if (conn != null && conn.isClosed()) return
            }
            if (!isGenerationActive(gen)) return
            callbackQueue.addLast(gen to block)
            if (!callbackDrainScheduled) {
                callbackDrainScheduled = true
                mainHandler.post { drainCallbacks() }
            }
        }
    }

    private fun drainCallbacks() {
        while (true) {
            val item: Pair<Long, () -> Unit>
            synchronized(callbackLock) {
                if (callbackQueue.isEmpty()) {
                    callbackDrainScheduled = false
                    callbackLock.notifyAll()
                    return
                }
                item = callbackQueue.removeFirst()
                callbackLock.notifyAll()
            }
            if (isGenerationActive(item.first) && ::controller.isInitialized) {
                item.second.invoke()
            }
        }
    }

    private fun isGenerationActive(gen: Long): Boolean {
        return isStarted && activeGeneration.get() == gen
    }

    private fun resolveDisplayName(): String {
        val raw = try {
            Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME)
        } catch (_: Exception) {
            null
        } ?: Build.MODEL ?: "Android"
        val cleaned = buildString {
            for (ch in raw) {
                if (ch.code in 0x20..0x7E || ch.code >= 0xA0) {
                    append(ch)
                } else if (ch == '\t' || ch == '\n' || ch == '\r') {
                    append(' ')
                }
            }
        }.trim().replace(Regex("\\s+"), " ")
        return cleaned.ifEmpty { "Android" }
    }

    private fun buildServiceInstanceName(uuid: String, display: String): String {
        val prefix = "$uuid "
        val maxDisplayBytes = MAX_INSTANCE_BYTES - prefix.toByteArray(Charsets.UTF_8).size
        val truncated = truncateUtf8(display, maxDisplayBytes).ifEmpty {
            truncateUtf8("Android", maxDisplayBytes)
        }
        return prefix + truncated
    }

    private fun truncateUtf8(text: String, maxBytes: Int): String {
        if (maxBytes <= 0) return ""
        val out = StringBuilder()
        var used = 0
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            val charCount = Character.charCount(cp)
            val sub = text.substring(i, i + charCount)
            val byteLen = sub.toByteArray(Charsets.UTF_8).size
            if (used + byteLen > maxBytes) break
            out.append(sub)
            used += byteLen
            i += charCount
        }
        return out.toString().trimEnd()
    }

    private fun parsePeerInstance(serviceName: String): Pair<String, String>? {
        if (serviceName.length < UUID_LEN + 1) return null
        if (serviceName[UUID_LEN] != ' ') return null
        val id = serviceName.substring(0, UUID_LEN)
        if (!isCanonicalUuid(id)) return null
        val display = serviceName.substring(UUID_LEN + 1).trim().ifEmpty { id.take(8) }
        return id to display
    }

    private fun isCanonicalUuid(value: String): Boolean {
        if (value.length != UUID_LEN) return false
        for (i in 0 until UUID_LEN) {
            val c = value[i]
            val isDash = i == 8 || i == 13 || i == 18 || i == 23
            if (isDash) {
                if (c != '-') return false
            } else if (c !in '0'..'9' && c !in 'a'..'f') {
                return false
            }
        }
        return true
    }

    private fun readExact(input: InputStream, length: Int): ByteArray {
        val buf = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val n = input.read(buf, offset, length - offset)
            if (n < 0) throw EOFException("Unexpected EOF during handshake")
            offset += n
        }
        return buf
    }

    private fun closeQuietly(socket: Socket) {
        try {
            socket.close()
        } catch (_: IOException) {
        }
    }

    private data class WifiEndpoint(val network: Network, val address: InetAddress)

    private class Connection(
        val epoch: Long,
        val generation: Long,
        val socket: Socket,
        val outbound: Boolean
    ) {
        @Volatile
        var remotePeerId: String? = null

        val locallyClosed = AtomicBoolean(false)
        private val opened = AtomicBoolean(false)
        private val closed = AtomicBoolean(false)
        private val closedNotified = AtomicBoolean(false)

        private val writeLock = Object()
        private val writeQueue = ArrayDeque<ByteArray>()
        private var queuedBytes = 0

        fun markOpened() {
            opened.set(true)
        }

        fun wasOpened(): Boolean = opened.get()

        fun isClosed(): Boolean = closed.get()

        fun markClosedNotified(): Boolean = closedNotified.compareAndSet(false, true)

        fun enqueueWrite(frame: ByteArray): Boolean {
            synchronized(writeLock) {
                if (closed.get()) return false
                if (writeQueue.size >= MAX_WRITE_QUEUE_ITEMS ||
                    queuedBytes + frame.size > MAX_WRITE_QUEUE_BYTES
                ) {
                    return false
                }
                writeQueue.addLast(frame)
                queuedBytes += frame.size
                writeLock.notifyAll()
                return true
            }
        }

        fun pollWrite(): ByteArray? {
            synchronized(writeLock) {
                while (writeQueue.isEmpty() && !closed.get()) {
                    try {
                        writeLock.wait()
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return null
                    }
                }
                if (closed.get()) return null
                val frame = writeQueue.removeFirst()
                queuedBytes -= frame.size
                return frame
            }
        }

        fun close(locallyInitiated: Boolean) {
            if (locallyInitiated) {
                locallyClosed.set(true)
            }
            if (!closed.compareAndSet(false, true)) return
            synchronized(writeLock) {
                writeQueue.clear()
                queuedBytes = 0
                writeLock.notifyAll()
            }
            try {
                socket.close()
            } catch (_: IOException) {
            }
        }
    }

    private companion object {
        private const val DIAGNOSTIC_TAG = "ODAIWalkie"
        private const val SERVICE_TYPE = "_odai-walkie._tcp."
        private const val UUID_LEN = 36
        private const val MAX_INSTANCE_BYTES = 63
        private const val HANDSHAKE_TIMEOUT_MS = 5_000
        private const val CONNECT_TIMEOUT_MS = 5_000
        private const val RESOLVE_TIMEOUT_MS = 6_000L
        private const val SERVER_BACKLOG = 16
        private const val READ_BUFFER_SIZE = 8_192
        private const val MAX_PENDING_HANDSHAKES = 8
        private const val MAX_TOTAL_CONNECTIONS = 16
        private const val MAX_WRITE_QUEUE_ITEMS = 64
        private const val MAX_WRITE_QUEUE_BYTES = 512 * 1024
        private const val MAX_CALLBACK_QUEUE_ITEMS = 128
    }
}
