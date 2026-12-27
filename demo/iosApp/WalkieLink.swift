import Foundation
import Network
import ODAIKitDemo
import UIKit

class IOSWalkieLink: NSObject, WalkieLinkPort {
    weak var controller: WalkieController?

    private static let serviceType = "_odai-walkie._tcp"
    private static let uuidLength = 36
    private static let maxServiceNameBytes = 63
    private static let maxTotalConnections = 8
    private static let maxPendingHandshakes = 4
    private static let maxReadChunkBytes = 16 * 1024
    private static let maxWriteQueueItems = 128
    private static let maxWriteQueueBytes = 512 * 1024
    private static let handshakeTimeoutSeconds: TimeInterval = 10.0
    private static let waitingTimeoutSeconds: TimeInterval = 5.0
    private static let dnsPolicyDeniedCode: Int32 = -65570

    private enum ConnectionState {
        case connecting
        case handshaking
        case open
        case closed
    }

    private final class PeerConnection {
        let epoch: Int64
        let generation: UInt64
        let outbound: Bool
        let expectedPeerId: String?
        let connection: NWConnection

        var state: ConnectionState = .connecting
        var remotePeerId: String?
        var handshakeBuffer = Data()
        var helloSent = false
        var writeQueue: [Data] = []
        var queuedWriteBytes: Int = 0
        var isSending = false
        var handshakeTimer: DispatchWorkItem?

        init(
            epoch: Int64,
            generation: UInt64,
            outbound: Bool,
            expectedPeerId: String?,
            connection: NWConnection
        ) {
            self.epoch = epoch
            self.generation = generation
            self.outbound = outbound
            self.expectedPeerId = expectedPeerId
            self.connection = connection
        }
    }

    private struct DiscoveredPeer {
        let id: String
        let name: String
        let endpoint: NWEndpoint
    }

    private var generation: UInt64 = 0
    private var nextEpoch: Int64 = 1
    private var isStarted = false
    private var selfId: String = ""
    private var didReportLinkFailure = false

    private var listener: NWListener?
    private var browser: NWBrowser?
    private var pathMonitor: NWPathMonitor?
    private var wasPathSatisfied: Bool?
    private var lastWiFiPathSignature: String?
    private var waitingTimer: DispatchWorkItem?

    private var discoveredPeers: [String: DiscoveredPeer] = [:]
    private var connectionsByEpoch: [Int64: PeerConnection] = [:]

    deinit {
        generation &+= 1
        listener?.cancel()
        browser?.cancel()
        pathMonitor?.cancel()
        waitingTimer?.cancel()
        for conn in connectionsByEpoch.values {
            conn.handshakeTimer?.cancel()
            conn.connection.cancel()
        }
    }

    func start(selfId: String) {
        runOnMain {
            self.startOnMain(selfId: selfId)
        }
    }

    func connect(peerId: String) {
        runOnMain {
            self.connectOnMain(peerId: peerId)
        }
    }

    func send(epoch: Int64, bytes: KotlinByteArray) {
        let data = Self.kotlinByteArrayToData(bytes)
        runOnMain {
            self.sendOnMain(epoch: epoch, data: data)
        }
    }

    func close(epoch: Int64) {
        runOnMain {
            self.closeOnMain(epoch: epoch)
        }
    }

    func stop() {
        runOnMain {
            self.stopOnMain()
        }
    }

    private func runOnMain(_ block: @escaping () -> Void) {
        if Thread.isMainThread {
            block()
        } else {
            DispatchQueue.main.async(execute: block)
        }
    }

    private func startOnMain(selfId: String) {
        generation &+= 1
        let gen = generation
        teardownActiveSession()

        guard Self.isCanonicalLowercaseUUID(selfId) else {
            controller?.linkFailed(reason: "Invalid selfId UUID")
            return
        }

        self.selfId = selfId
        self.isStarted = true
        self.didReportLinkFailure = false
        self.wasPathSatisfied = nil

        startPathMonitor(generation: gen)
        startListener(generation: gen)
        startBrowser(generation: gen)
    }

    private func stopOnMain() {
        generation &+= 1
        teardownActiveSession()
    }

    private func teardownActiveSession() {
        isStarted = false
        selfId = ""
        didReportLinkFailure = false
        self.wasPathSatisfied = nil
        lastWiFiPathSignature = nil

        waitingTimer?.cancel()
        waitingTimer = nil

        listener?.stateUpdateHandler = nil
        listener?.newConnectionHandler = nil
        listener?.cancel()
        listener = nil

        browser?.stateUpdateHandler = nil
        browser?.browseResultsChangedHandler = nil
        browser?.cancel()
        browser = nil

        pathMonitor?.pathUpdateHandler = nil
        pathMonitor?.cancel()
        pathMonitor = nil

        discoveredPeers.removeAll()

        let active = Array(connectionsByEpoch.values)
        connectionsByEpoch.removeAll()
        for conn in active {
            conn.state = .closed
            conn.handshakeTimer?.cancel()
            conn.handshakeTimer = nil
            conn.writeQueue.removeAll()
            conn.queuedWriteBytes = 0
            conn.connection.stateUpdateHandler = nil
            conn.connection.pathUpdateHandler = nil
            conn.connection.viabilityUpdateHandler = nil
            conn.connection.cancel()
        }
    }

    private func startPathMonitor(generation gen: UInt64) {
        let monitor = NWPathMonitor(requiredInterfaceType: .wifi)
        monitor.pathUpdateHandler = { [weak self] path in
            guard let self = self, self.generation == gen, self.isStarted else { return }
            let satisfied = path.status == .satisfied && path.usesInterfaceType(.wifi)
            let signature = Self.wifiPathSignature(path)
            let previous = self.wasPathSatisfied
            let previousSignature = self.lastWiFiPathSignature
            self.wasPathSatisfied = satisfied

            if previous == nil {
                self.lastWiFiPathSignature = satisfied ? signature : nil
                if !satisfied {
                    self.reportLinkFailure(generation: gen, reason: "WiFi network unavailable")
                }
                return
            }
            if !satisfied {
                self.lastWiFiPathSignature = nil
                if previous == true {
                    self.invalidateSessionOnNetworkChange(
                        generation: gen, reason: "WiFi network lost; retry Walkie link."
                    )
                }
                return
            }
            if previous == true, let previousSignature, previousSignature != signature {
                self.invalidateSessionOnNetworkChange(
                    generation: gen, reason: "WiFi network changed; retry Walkie link."
                )
                return
            }
            self.lastWiFiPathSignature = signature
        }
        self.pathMonitor = monitor
        monitor.start(queue: .main)
    }

    private func startListener(generation gen: UInt64) {
        do {
            let params = Self.makeWiFiTCPParameters()
            let nwListener = try NWListener(using: params)
            let serviceName = Self.makeServiceName(selfId: selfId, displayName: UIDevice.current.name)
            nwListener.service = NWListener.Service(name: serviceName, type: Self.serviceType)

            nwListener.stateUpdateHandler = { [weak self] state in
                guard let self = self, self.generation == gen, self.isStarted else { return }
                self.handleDiscoveryState(state, source: "Listener", generation: gen)
            }

            nwListener.newConnectionHandler = { [weak self] newConnection in
                guard let self = self, self.generation == gen, self.isStarted else {
                    newConnection.cancel()
                    return
                }
                self.handleInboundConnection(newConnection, generation: gen)
            }

            self.listener = nwListener
            nwListener.start(queue: .main)
        } catch {
            reportLinkFailure(generation: gen, reason: "Failed to start listener: \(error.localizedDescription)")
        }
    }

    private func startBrowser(generation gen: UInt64) {
        let params = NWParameters()
        params.requiredInterfaceType = .wifi
        params.includePeerToPeer = false

        let descriptor = NWBrowser.Descriptor.bonjour(type: Self.serviceType, domain: nil)
        let nwBrowser = NWBrowser(for: descriptor, using: params)

        nwBrowser.stateUpdateHandler = { [weak self] state in
            guard let self = self, self.generation == gen, self.isStarted else { return }
            self.handleDiscoveryState(state, source: "Browser", generation: gen)
        }

        nwBrowser.browseResultsChangedHandler = { [weak self] results, _ in
            guard let self = self, self.generation == gen, self.isStarted else { return }
            self.handleBrowseResults(results, generation: gen)
        }

        self.browser = nwBrowser
        nwBrowser.start(queue: .main)
    }

    private func handleDiscoveryState(_ state: NWListener.State, source: String, generation gen: UInt64) {
        switch state {
        case .ready:
            cancelWaitingTimer()
        case .waiting(let error):
            handleWaitingError(error, source: source, generation: gen)
        case .failed(let error):
            reportLinkFailure(generation: gen, reason: "\(source) failed: \(error.localizedDescription)")
        default:
            break
        }
    }

    private func handleDiscoveryState(_ state: NWBrowser.State, source: String, generation gen: UInt64) {
        switch state {
        case .ready:
            cancelWaitingTimer()
        case .waiting(let error):
            handleWaitingError(error, source: source, generation: gen)
        case .failed(let error):
            reportLinkFailure(generation: gen, reason: "\(source) failed: \(error.localizedDescription)")
        default:
            break
        }
    }

    private func handleWaitingError(_ error: NWError, source: String, generation gen: UInt64) {
        if Self.isPolicyDenied(error) {
            cancelWaitingTimer()
            reportLinkFailure(
                generation: gen,
                reason: "Local network permission denied. Enable Local Network access in Settings and retry."
            )
            return
        }
        scheduleWaitingTimeout(source: source, error: error, generation: gen)
    }

    private func scheduleWaitingTimeout(source: String, error: NWError, generation gen: UInt64) {
        guard waitingTimer == nil else { return }
        let work = DispatchWorkItem { [weak self] in
            guard let self = self, self.generation == gen, self.isStarted else { return }
            self.waitingTimer = nil
            self.reportLinkFailure(
                generation: gen,
                reason: "\(source) waiting for WiFi/local network: \(error.localizedDescription)"
            )
        }
        waitingTimer = work
        DispatchQueue.main.asyncAfter(deadline: .now() + Self.waitingTimeoutSeconds, execute: work)
    }

    private func cancelWaitingTimer() {
        waitingTimer?.cancel()
        waitingTimer = nil
    }

    private func reportLinkFailure(generation gen: UInt64, reason: String) {
        guard generation == gen, isStarted, !didReportLinkFailure else { return }
        didReportLinkFailure = true
        cancelWaitingTimer()
        controller?.linkFailed(reason: reason)
    }

    private func handleBrowseResults(_ results: Set<NWBrowser.Result>, generation gen: UInt64) {
        guard generation == gen, isStarted else { return }
        var updated: [String: DiscoveredPeer] = [:]
        for result in results {
            if case .service(let name, _, _, _) = result.endpoint,
               let parsed = Self.parseServiceName(name),
               parsed.id != selfId {
                updated[parsed.id] = DiscoveredPeer(
                    id: parsed.id,
                    name: parsed.name,
                    endpoint: result.endpoint
                )
            }
        }

        let removedIds = discoveredPeers.keys.filter { updated[$0] == nil }.sorted()
        for peerId in removedIds {
            discoveredPeers.removeValue(forKey: peerId)
            guard generation == gen, isStarted else { return }
            controller?.peerLost(id: peerId)
        }

        let sortedIds = updated.keys.sorted()
        for peerId in sortedIds {
            guard let nextPeer = updated[peerId] else { continue }
            let previous = discoveredPeers[peerId]
            discoveredPeers[peerId] = nextPeer
            if previous == nil || previous?.name != nextPeer.name {
                guard generation == gen, isStarted else { return }
                controller?.peerFound(id: nextPeer.id, name: nextPeer.name)
            }
        }
    }

    private var pendingHandshakeCount: Int {
        connectionsByEpoch.values.reduce(0) { count, conn in
            count + ((conn.state == .connecting || conn.state == .handshaking) ? 1 : 0)
        }
    }

    private func connectOnMain(peerId: String) {
        guard isStarted else {
            controller?.linkFailed(reason: "Walkie link not started")
            return
        }
        guard let target = discoveredPeers[peerId] else {
            controller?.linkFailed(reason: "Peer not available: \(peerId)")
            return
        }
        guard connectionsByEpoch.count < Self.maxTotalConnections,
              pendingHandshakeCount < Self.maxPendingHandshakes else {
            controller?.linkFailed(reason: "Connection limit reached")
            return
        }

        let epoch = allocateEpoch()
        let nwConn = NWConnection(to: target.endpoint, using: Self.makeWiFiTCPParameters(ipv4Only: true))
        let peerConn = PeerConnection(
            epoch: epoch,
            generation: generation,
            outbound: true,
            expectedPeerId: peerId,
            connection: nwConn
        )
        connectionsByEpoch[epoch] = peerConn
        startConnection(peerConn)
    }

    private func handleInboundConnection(_ nwConn: NWConnection, generation gen: UInt64) {
        guard generation == gen, isStarted else {
            nwConn.cancel()
            return
        }
        guard connectionsByEpoch.count < Self.maxTotalConnections,
              pendingHandshakeCount < Self.maxPendingHandshakes else {
            nwConn.cancel()
            return
        }

        let epoch = allocateEpoch()
        let peerConn = PeerConnection(
            epoch: epoch,
            generation: gen,
            outbound: false,
            expectedPeerId: nil,
            connection: nwConn
        )
        connectionsByEpoch[epoch] = peerConn
        startConnection(peerConn)
    }

    private func startConnection(_ peerConn: PeerConnection) {
        let gen = peerConn.generation
        let epoch = peerConn.epoch

        let timeout = DispatchWorkItem { [weak self, weak peerConn] in
            guard let self = self, let peerConn = peerConn,
                  self.generation == gen, peerConn.state != .open, peerConn.state != .closed else { return }
            self.failConnectionBeforeOpen(peerConn, reason: "Connection handshake timed out")
        }
        peerConn.handshakeTimer = timeout
        DispatchQueue.main.asyncAfter(deadline: .now() + Self.handshakeTimeoutSeconds, execute: timeout)

        peerConn.connection.stateUpdateHandler = { [weak self, weak peerConn] state in
            guard let self = self, let peerConn = peerConn,
                  self.generation == gen, peerConn.state != .closed else { return }
            self.handleConnectionState(state, for: peerConn)
        }
        peerConn.connection.pathUpdateHandler = { [weak self, weak peerConn] path in
            guard let self = self, let peerConn = peerConn,
                  self.generation == gen, peerConn.state != .closed else { return }
            self.handleConnectionPathUpdate(path, generation: gen)
        }
        peerConn.connection.viabilityUpdateHandler = { [weak self, weak peerConn] isViable in
            guard let self = self, let peerConn = peerConn,
                  self.generation == gen, peerConn.state == .open, !isViable else { return }
            self.invalidateSessionOnNetworkChange(
                generation: gen, reason: "WiFi path is no longer viable; retry Walkie link."
            )
        }

        peerConn.connection.start(queue: .main)
    }

    private func handleConnectionState(_ state: NWConnection.State, for peerConn: PeerConnection) {
        switch state {
        case .ready:
            if peerConn.state == .connecting {
                peerConn.state = .handshaking
                sendHello(on: peerConn)
                receiveHello(on: peerConn)
            }
        case .waiting(let error):
            if Self.isPolicyDenied(error) {
                failOrCloseConnection(peerConn, reason: "Local network permission denied")
            }
        case .failed(let error):
            failOrCloseConnection(peerConn, reason: error.localizedDescription)
        case .cancelled:
            if peerConn.state == .open {
                closeAndNotify(peerConn, reason: "Connection cancelled")
            } else if peerConn.state != .closed {
                failConnectionBeforeOpen(peerConn, reason: "Connection cancelled")
            }
        default:
            break
        }
    }

    private func sendHello(on peerConn: PeerConnection) {
        let gen = peerConn.generation
        guard let helloData = selfId.data(using: .ascii), helloData.count == Self.uuidLength else {
            failConnectionBeforeOpen(peerConn, reason: "Invalid local UUID")
            return
        }

        peerConn.connection.send(content: helloData, completion: .contentProcessed { [weak self, weak peerConn] error in
            guard let self = self, let peerConn = peerConn,
                  self.generation == gen, peerConn.state != .closed else { return }
            if let error = error {
                self.failOrCloseConnection(peerConn, reason: "HELLO send failed: \(error.localizedDescription)")
                return
            }
            peerConn.helloSent = true
            self.tryCompleteHandshake(peerConn)
        })
    }

    private func receiveHello(on peerConn: PeerConnection) {
        let gen = peerConn.generation
        let remaining = Self.uuidLength - peerConn.handshakeBuffer.count
        guard remaining > 0 else { return }

        peerConn.connection.receive(minimumIncompleteLength: 1, maximumLength: remaining) { [weak self, weak peerConn] content, _, isComplete, error in
            guard let self = self, let peerConn = peerConn,
                  self.generation == gen, peerConn.state == .handshaking else { return }

            if let data = content, !data.isEmpty {
                peerConn.handshakeBuffer.append(data)
            }

            if peerConn.handshakeBuffer.count == Self.uuidLength {
                guard let remoteId = Self.parseCanonicalLowercaseUUID(peerConn.handshakeBuffer),
                      remoteId != self.selfId else {
                    self.failConnectionBeforeOpen(peerConn, reason: "Invalid remote HELLO UUID")
                    return
                }
                if peerConn.outbound, let expected = peerConn.expectedPeerId, remoteId != expected {
                    self.failConnectionBeforeOpen(peerConn, reason: "Remote peer UUID mismatch")
                    return
                }
                peerConn.remotePeerId = remoteId
                if isComplete || error != nil {
                    self.failConnectionBeforeOpen(peerConn, reason: error?.localizedDescription ?? "EOF during handshake")
                    return
                }
                self.tryCompleteHandshake(peerConn)
                return
            }

            if let error = error {
                self.failConnectionBeforeOpen(peerConn, reason: error.localizedDescription)
            } else if isComplete {
                self.failConnectionBeforeOpen(peerConn, reason: "Unexpected EOF during handshake")
            } else {
                self.receiveHello(on: peerConn)
            }
        }
    }

    private func tryCompleteHandshake(_ peerConn: PeerConnection) {
        guard peerConn.state == .handshaking,
              peerConn.helloSent,
              let remotePeerId = peerConn.remotePeerId else { return }

        peerConn.handshakeTimer?.cancel()
        peerConn.handshakeTimer = nil
        peerConn.state = .open

        let gen = peerConn.generation
        controller?.opened(peer: remotePeerId, epoch: peerConn.epoch, outbound: peerConn.outbound)

        guard self.generation == gen, peerConn.state == .open else { return }
        receiveNext(on: peerConn)
    }

    private func receiveNext(on peerConn: PeerConnection) {
        let gen = peerConn.generation
        guard generation == gen, peerConn.state == .open else { return }

        peerConn.connection.receive(minimumIncompleteLength: 1, maximumLength: Self.maxReadChunkBytes) { [weak self, weak peerConn] content, _, isComplete, error in
            guard let self = self, let peerConn = peerConn,
                  self.generation == gen, peerConn.state == .open else { return }

            if let data = content, !data.isEmpty, let remotePeerId = peerConn.remotePeerId {
                let kba = Self.dataToKotlinByteArray(data)
                self.controller?.bytes(peer: remotePeerId, epoch: peerConn.epoch, bytes: kba)
            }

            guard self.generation == gen, peerConn.state == .open else { return }

            if let error = error {
                self.closeAndNotify(peerConn, reason: error.localizedDescription)
            } else if isComplete {
                self.closeAndNotify(peerConn, reason: "EOF")
            } else {
                self.receiveNext(on: peerConn)
            }
        }
    }

    private func sendOnMain(epoch: Int64, data: Data) {
        guard isStarted, let peerConn = connectionsByEpoch[epoch], peerConn.state == .open else { return }
        guard !data.isEmpty else { return }

        if peerConn.writeQueue.count >= Self.maxWriteQueueItems ||
            peerConn.queuedWriteBytes + data.count > Self.maxWriteQueueBytes {
            closeAndNotify(peerConn, reason: "Send queue overflow")
            return
        }

        peerConn.writeQueue.append(data)
        peerConn.queuedWriteBytes += data.count
        pumpWriteQueue(peerConn)
    }

    private func pumpWriteQueue(_ peerConn: PeerConnection) {
        guard peerConn.state == .open, !peerConn.isSending, !peerConn.writeQueue.isEmpty else { return }

        let gen = peerConn.generation
        let nextData = peerConn.writeQueue.removeFirst()
        peerConn.queuedWriteBytes -= nextData.count
        peerConn.isSending = true

        peerConn.connection.send(content: nextData, completion: .contentProcessed { [weak self, weak peerConn] error in
            guard let self = self, let peerConn = peerConn,
                  self.generation == gen, peerConn.state == .open else { return }

            peerConn.isSending = false
            if let error = error {
                self.closeAndNotify(peerConn, reason: error.localizedDescription)
            } else {
                self.pumpWriteQueue(peerConn)
            }
        })
    }

    private func closeOnMain(epoch: Int64) {
        guard let peerConn = connectionsByEpoch.removeValue(forKey: epoch) else { return }
        peerConn.state = .closed
        peerConn.handshakeTimer?.cancel()
        peerConn.handshakeTimer = nil
        peerConn.writeQueue.removeAll()
        peerConn.queuedWriteBytes = 0
        peerConn.connection.stateUpdateHandler = nil
        peerConn.connection.pathUpdateHandler = nil
        peerConn.connection.viabilityUpdateHandler = nil
        peerConn.connection.cancel()
    }

    private func failOrCloseConnection(_ peerConn: PeerConnection, reason: String) {
        if peerConn.state == .open {
            closeAndNotify(peerConn, reason: reason)
        } else if peerConn.state != .closed {
            failConnectionBeforeOpen(peerConn, reason: reason)
        }
    }

    private func failConnectionBeforeOpen(_ peerConn: PeerConnection, reason: String) {
        let gen = peerConn.generation
        let wasOutbound = peerConn.outbound
        closeOnMain(epoch: peerConn.epoch)
        if wasOutbound && generation == gen && isStarted {
            controller?.linkFailed(reason: reason)
        }
    }

    private func closeAndNotify(_ peerConn: PeerConnection, reason: String) {
        let gen = peerConn.generation
        let epoch = peerConn.epoch
        guard peerConn.state != .closed else { return }
        closeOnMain(epoch: epoch)
        guard generation == gen, isStarted else { return }
        controller?.closed(epoch: epoch, reason: reason)
    }

    private func handleConnectionPathUpdate(_ path: NWPath, generation gen: UInt64) {
        guard generation == gen, isStarted, wasPathSatisfied == true else { return }
        guard path.status == .satisfied && path.usesInterfaceType(.wifi) else {
            invalidateSessionOnNetworkChange(
                generation: gen, reason: "WiFi network changed; retry Walkie link."
            )
            return
        }
        let signature = Self.wifiPathSignature(path)
        if let previousSignature = lastWiFiPathSignature, previousSignature != signature {
            invalidateSessionOnNetworkChange(
                generation: gen, reason: "WiFi network changed; retry Walkie link."
            )
        }
    }

    private func invalidateSessionOnNetworkChange(generation gen: UInt64, reason: String) {
        guard generation == gen, isStarted else { return }
        generation &+= 1
        teardownActiveSession()
        controller?.linkFailed(reason: reason)
    }

    private static func wifiPathSignature(_ path: NWPath) -> String {
        let interfaces = path.availableInterfaces
            .filter { $0.type == .wifi }
            .map { "\($0.index):\($0.name)" }
            .sorted()
        return "\(interfaces.joined(separator: ","))|\(path.supportsIPv4)|\(path.supportsIPv6)|\(path.supportsDNS)|\(path.isExpensive)|\(path.isConstrained)"
    }

    private func closeAllConnectionsOnNetworkLoss(generation gen: UInt64, reason: String) {
        let allConns = Array(connectionsByEpoch.values)
        for conn in allConns {
            guard generation == gen, isStarted else { return }
            if conn.state == .open {
                closeAndNotify(conn, reason: reason)
            } else if conn.state != .closed {
                closeOnMain(epoch: conn.epoch)
            }
        }
    }

    private func allocateEpoch() -> Int64 {
        let epoch = nextEpoch
        if nextEpoch < Int64.max {
            nextEpoch += 1
        } else {
            nextEpoch = 1
        }
        return epoch
    }

    private static func makeWiFiTCPParameters(ipv4Only: Bool = false) -> NWParameters {
        let params = NWParameters.tcp
        params.requiredInterfaceType = .wifi
        params.includePeerToPeer = false
        if ipv4Only, let ipOptions = params.defaultProtocolStack.internetProtocol as? NWProtocolIP.Options {
            ipOptions.version = .v4
        }
        if let tcpOptions = params.defaultProtocolStack.transportProtocol as? NWProtocolTCP.Options {
            tcpOptions.noDelay = true
        }
        return params
    }

    private static func isPolicyDenied(_ error: NWError) -> Bool {
        if case .dns(let code) = error {
            return code == dnsPolicyDeniedCode
        }
        return false
    }

    private static func makeServiceName(selfId: String, displayName: String) -> String {
        let cleanedScalars = displayName.unicodeScalars.filter { scalar in
            scalar.value >= 0x20 && scalar.value != 0x7F
        }
        let sanitized = String(String.UnicodeScalarView(cleanedScalars))
            .trimmingCharacters(in: .whitespacesAndNewlines)
        let effectiveDisplay = sanitized.isEmpty ? "iOS" : sanitized

        var result = selfId + " "
        var byteCount = result.utf8.count

        for char in effectiveDisplay {
            let charBytes = char.utf8.count
            if byteCount + charBytes > maxServiceNameBytes {
                break
            }
            result.append(char)
            byteCount += charBytes
        }
        return result
    }

    private static func parseServiceName(_ serviceName: String) -> (id: String, name: String)? {
        let utf8 = Array(serviceName.utf8)
        guard utf8.count > uuidLength else { return nil }
        guard utf8[uuidLength] == 0x20 else { return nil }

        let uuidData = Data(utf8[0..<uuidLength])
        guard let uuid = parseCanonicalLowercaseUUID(uuidData) else { return nil }

        let suffixData = Data(utf8[(uuidLength + 1)...])
        let rawDisplay = String(data: suffixData, encoding: .utf8)?
            .trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        let display = rawDisplay.isEmpty ? uuid : rawDisplay
        return (uuid, display)
    }

    private static func isCanonicalLowercaseUUID(_ value: String) -> Bool {
        let utf8 = value.utf8
        guard utf8.count == uuidLength else { return false }
        return parseCanonicalLowercaseUUID(Data(utf8)) != nil
    }

    private static func parseCanonicalLowercaseUUID(_ data: Data) -> String? {
        guard data.count == uuidLength else { return nil }
        for (index, byte) in data.enumerated() {
            if index == 8 || index == 13 || index == 18 || index == 23 {
                if byte != 0x2D { return nil }
            } else {
                let isDigit = (byte >= 0x30 && byte <= 0x39)
                let isLowerHex = (byte >= 0x61 && byte <= 0x66)
                if !isDigit && !isLowerHex { return nil }
            }
        }
        return String(data: data, encoding: .ascii)
    }

    private static func dataToKotlinByteArray(_ data: Data) -> KotlinByteArray {
        let array = KotlinByteArray(size: Int32(data.count))
        for (index, byte) in data.enumerated() {
            array.set(index: Int32(index), value: Int8(bitPattern: byte))
        }
        return array
    }

    private static func kotlinByteArrayToData(_ array: KotlinByteArray) -> Data {
        let count = Int(array.size)
        guard count > 0 else { return Data() }
        var data = Data(count: count)
        for index in 0..<count {
            data[index] = UInt8(bitPattern: array.get(index: Int32(index)))
        }
        return data
    }
}
