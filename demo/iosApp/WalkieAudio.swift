import AVFoundation
@preconcurrency import ODAIKitDemo

private final class OVEmitBox {
    var data = Data()
}

private let ovEmitCallback: OVEmit = { ctx, pcm, frames in
    guard let ctx, let pcm, frames > 0 else { return }
    let box = Unmanaged<OVEmitBox>.fromOpaque(ctx).takeUnretainedValue()
    let byteCount = frames * MemoryLayout<Int16>.stride
    pcm.withMemoryRebound(to: UInt8.self, capacity: byteCount) { bytes in
        box.data.append(bytes, count: byteCount)
    }
}

private final class BoundedFloatQueue {
    private let lock = NSLock()
    private var items: [[Float]] = []
    private let maxItems: Int
    private var accepting = false
    private var overloaded = false

    init(maxItems: Int = 64) {
        self.maxItems = maxItems
    }

    func reset(accepting: Bool) {
        lock.lock()
        items.removeAll(keepingCapacity: true)
        self.accepting = accepting
        self.overloaded = false
        lock.unlock()
    }

    func stopAccepting() {
        lock.lock()
        accepting = false
        lock.unlock()
    }

    enum EnqueueResult {
        case enqueued(wasEmpty: Bool)
        case ignored
        case overloaded
    }

    func enqueue(_ samples: [Float]) -> EnqueueResult {
        lock.lock()
        defer { lock.unlock() }
        guard accepting, !overloaded else { return .ignored }
        if items.count >= maxItems {
            overloaded = true
            accepting = false
            items.removeAll(keepingCapacity: false)
            return .overloaded
        }
        let wasEmpty = items.isEmpty
        items.append(samples)
        return .enqueued(wasEmpty: wasEmpty)
    }

    func dequeueAll() -> [[Float]] {
        lock.lock()
        let batch = items
        items.removeAll(keepingCapacity: true)
        lock.unlock()
        return batch
    }

    func dequeueOne() -> [Float]? {
        lock.lock()
        defer { lock.unlock() }
        guard !items.isEmpty else { return nil }
        return items.removeFirst()
    }
}

private final class RxPlaybackLedger: @unchecked Sendable {
    private let lock = NSLock()
    private let maxPendingDurationNanoseconds: UInt64 = 2_000_000_000
    private let maxPendingBuffers = 512
    private var pendingDurationNanoseconds: UInt64 = 0
    private var pendingBuffers = 0
    private var ended = false
    private var aborted = false
    private var drainDelivered = false

    func reserve(frames: Int, sampleRate: Int32) -> Bool {
        guard let duration = durationNanoseconds(frames: frames, sampleRate: sampleRate) else { return false }
        lock.lock()
        defer { lock.unlock() }
        guard !aborted, !ended,
              pendingBuffers < maxPendingBuffers,
              duration <= maxPendingDurationNanoseconds - pendingDurationNanoseconds else { return false }
        pendingDurationNanoseconds += duration
        pendingBuffers += 1
        return true
    }

    func completeBuffer(frames: Int, sampleRate: Int32) -> Bool {
        guard let duration = durationNanoseconds(frames: frames, sampleRate: sampleRate) else { return false }
        lock.lock()
        defer { lock.unlock() }
        guard !aborted, pendingBuffers > 0, pendingDurationNanoseconds >= duration else { return false }
        pendingDurationNanoseconds -= duration
        pendingBuffers -= 1
        return claimDrainIfReady()
    }

    func markEnded() -> Bool {
        lock.lock()
        defer { lock.unlock() }
        guard !aborted else { return false }
        ended = true
        return claimDrainIfReady()
    }

    func abort() {
        lock.lock()
        aborted = true
        pendingDurationNanoseconds = 0
        pendingBuffers = 0
        lock.unlock()
    }

    private func durationNanoseconds(frames: Int, sampleRate: Int32) -> UInt64? {
        guard frames > 0, sampleRate > 0 else { return nil }
        let duration = ceil(Double(frames) * 1_000_000_000 / Double(sampleRate))
        guard duration.isFinite, duration > 0,
              duration <= Double(maxPendingDurationNanoseconds) else { return nil }
        return UInt64(duration)
    }

    private func claimDrainIfReady() -> Bool {
        guard ended, !aborted, !drainDelivered, pendingBuffers == 0 else { return false }
        drainDelivered = true
        return true
    }
}

private final class TxCapture {
    let ticket: UInt64
    let epoch: Int64
    let turn: Int64
    let useAi: Bool
    let queue = BoundedFloatQueue(maxItems: 64)

    private let lock = NSLock()
    private var closed = false

    init(ticket: UInt64, epoch: Int64, turn: Int64, useAi: Bool) {
        self.ticket = ticket
        self.epoch = epoch
        self.turn = turn
        self.useAi = useAi
        queue.reset(accepting: true)
    }

    func stopAccepting() {
        queue.stopAccepting()
    }

    func close() {
        lock.lock()
        closed = true
        queue.stopAccepting()
        lock.unlock()
    }

    func withOpen(_ body: () -> Void) {
        lock.lock()
        let isOpen = !closed
        lock.unlock()
        guard isOpen else { return }
        body()
    }
}

final class IOSWalkieAudio: NSObject, WalkieAudioPort, @unchecked Sendable {
    weak var controller: WalkieController?

    private let workerQueue = DispatchQueue(label: "io.ondeviceai.demo.walkie.audio.worker", qos: .userInitiated)
    private var txContext: TxCapture?
    private var captureTapInstalled = false
    private let maxTxChunkBytes = 8192

    private var generation: UInt64 = 0
    private var txTicket: UInt64 = 0
    private var rxTicket: UInt64 = 0

    private var activeTxEpoch: Int64?
    private var activeTxTurn: Int64?
    private var txFinishing = false
    private var txReadySent = false

    private var activeRxEpoch: Int64?
    private var activeRxTurn: Int64?
    private var rxLedger: RxPlaybackLedger?

    private var captureEngine: AVAudioEngine?
    private var playEngine: AVAudioEngine?
    private var playerNode: AVAudioPlayerNode?
    private var playFormat: AVAudioFormat?

    // Worker-queue owned native handles
    private var rvSession: OpaquePointer?
    private var aiStream: OpaquePointer?
    private var aiAssetsPath: String?

    private var sessionConfiguredForRecord = false
    private var sessionActive = false
    private var transitioningSession = false
    private var observers: [NSObjectProtocol] = []

    override init() {
        super.init()
        installObservers()
    }

    deinit {
        observers.forEach { NotificationCenter.default.removeObserver($0) }
        observers.removeAll()
        if captureTapInstalled {
            captureEngine?.inputNode.removeTap(onBus: 0)
            captureTapInstalled = false
        }
        captureEngine?.stop()
        playerNode?.stop()
        playEngine?.stop()
        if let rv = rvSession {
            rv_destroy(rv)
            rvSession = nil
        }
        if let ai = aiStream {
            openvoice_stream_abort(ai)
            openvoice_stream_destroy(ai)
            aiStream = nil
        }
    }

    // MARK: - WalkieAudioPort

    func canRecord() -> Bool {
        AVAudioSession.sharedInstance().recordPermission == .granted
    }

    func requestRecord() {
        let ticket = generation
        let session = AVAudioSession.sharedInstance()
        switch session.recordPermission {
        case .granted:
            DispatchQueue.main.async { [weak self] in
                guard let self, self.generation == ticket else { return }
                self.controller?.permissionResult(granted: true)
            }
        case .denied:
            DispatchQueue.main.async { [weak self] in
                guard let self, self.generation == ticket else { return }
                self.controller?.permissionResult(granted: false)
            }
        case .undetermined:
            session.requestRecordPermission { [weak self] granted in
                DispatchQueue.main.async { [weak self] in
                    guard let self, self.generation == ticket else { return }
                    self.controller?.permissionResult(granted: granted)
                }
            }
        @unknown default:
            DispatchQueue.main.async { [weak self] in
                guard let self, self.generation == ticket else { return }
                self.controller?.permissionResult(granted: false)
            }
        }
    }

    func prepareAi() {
        let ticket = generation
        workerQueue.async { [weak self] in
            guard let self else { return }
            let result = self.ensureAiStreamOnWorker()
            DispatchQueue.main.async { [weak self] in
                guard let self else { return }
                guard self.generation == ticket else { return }
                self.controller?.aiPrepared(available: result.available, reason: result.reason)
            }
        }
    }

    func startTx(epoch: Int64, turn: Int64, voice: WalkieVoice) {
        guard canRecord() else {
            controller?.audioFailed(epoch: epoch, turn: turn, reason: "Microphone permission not granted")
            return
        }

        cancelTxInternal()

        txTicket &+= 1
        let ticket = txTicket
        guard let voiceConfig = voiceConfiguration(voice.name) else {
            controller?.audioFailed(epoch: epoch, turn: turn, reason: "Unsupported voice: \(voice.name)")
            return
        }
        let useAi = voiceConfig.useAi
        let nativeVoice = voiceConfig.openVoiceName
        let capture = TxCapture(ticket: ticket, epoch: epoch, turn: turn, useAi: useAi)

        activeTxEpoch = epoch
        activeTxTurn = turn
        txContext = capture
        txFinishing = false
        txReadySent = false

        guard configureAudioSession(forRecording: true) else {
            clearTxState()
            controller?.audioFailed(epoch: epoch, turn: turn, reason: "Failed to configure audio session for recording")
            return
        }

        let engine = AVAudioEngine()
        let inputNode = engine.inputNode
        let hwFormat = inputNode.outputFormat(forBus: 0)
        let hwRate = Int(hwFormat.sampleRate.rounded())
        guard hwRate > 0, hwFormat.channelCount > 0 else {
            clearTxState()
            controller?.audioFailed(epoch: epoch, turn: turn, reason: "Microphone input format unavailable")
            return
        }

        guard let tapFormat = AVAudioFormat(
            commonFormat: .pcmFormatFloat32,
            sampleRate: hwFormat.sampleRate,
            channels: hwFormat.channelCount,
            interleaved: false
        ) else {
            clearTxState()
            controller?.audioFailed(epoch: epoch, turn: turn, reason: "Unsupported microphone format")
            return
        }

        let wireRate: Int
        if useAi {
            wireRate = 22050
        } else {
            guard hwRate == 44100 || hwRate == 48000 else {
                clearTxState()
                controller?.audioFailed(epoch: epoch, turn: turn, reason: "Unsupported hardware sample rate \(hwRate) Hz for DSP")
                return
            }
            wireRate = hwRate
        }

        captureEngine = engine

        let genSnapshot = generation
        let voiceName = voice.name
        let rvRole = voiceConfig.rvRole

        workerQueue.async { [weak self] in
            guard let self else { return }
            capture.withOpen {
                self.destroyRvSessionOnWorker()
                if let stream = self.aiStream {
                    openvoice_stream_abort(stream)
                }

                if useAi {
                    let prep = self.ensureAiStreamOnWorker()
                    guard prep.available, let stream = self.aiStream else {
                        DispatchQueue.main.async { [weak self] in
                            self?.failActiveTx(ticket: ticket, epoch: epoch, turn: turn, reason: prep.reason.isEmpty ? "OpenVoice stream unavailable" : prep.reason)
                        }
                        return
                    }
                    guard let nativeVoice else {
                        DispatchQueue.main.async { [weak self] in
                            self?.failActiveTx(ticket: ticket, epoch: epoch, turn: turn, reason: "Unsupported OpenVoice mapping for voice \(voiceName)")
                        }
                        return
                    }
                    if !self.beginOpenVoiceStream(stream: stream, nativeVoice: nativeVoice, inputRate: hwRate) {
                        DispatchQueue.main.async { [weak self] in
                            self?.failActiveTx(ticket: ticket, epoch: epoch, turn: turn, reason: "OpenVoice stream failed to begin for voice \(voiceName)")
                        }
                        return
                    }
                } else {
                    guard let session = rv_create(Int32(wireRate), rvRole) else {
                        DispatchQueue.main.async { [weak self] in
                            self?.failActiveTx(ticket: ticket, epoch: epoch, turn: turn, reason: "DSP engine creation failed")
                        }
                        return
                    }
                    self.rvSession = session
                }

                DispatchQueue.main.async { [weak self] in
                    guard let self else { return }
                    guard self.generation == genSnapshot,
                          self.txContext === capture,
                          self.txTicket == ticket,
                          self.activeTxEpoch == epoch,
                          self.activeTxTurn == turn,
                          let currentEngine = self.captureEngine else {
                        return
                    }

                    if self.txFinishing {
                        self.txReadySent = true
                        self.controller?.audioReady(epoch: epoch, turn: turn, rate: Int32(wireRate))
                        self.enqueueFinishOnWorker(context: capture)
                        return
                    }

                    inputNode.installTap(onBus: 0, bufferSize: 2048, format: tapFormat) { [weak self] buffer, _ in
                        self?.handleTapBuffer(buffer, context: capture)
                    }
                    self.captureTapInstalled = true

                    do {
                        currentEngine.prepare()
                        try currentEngine.start()
                    } catch {
                        if self.captureTapInstalled {
                            inputNode.removeTap(onBus: 0)
                            self.captureTapInstalled = false
                        }
                        self.failActiveTx(ticket: ticket, epoch: epoch, turn: turn, reason: "Audio capture start failed: \(error.localizedDescription)")
                        return
                    }

                    self.txReadySent = true
                    self.controller?.audioReady(epoch: epoch, turn: turn, rate: Int32(wireRate))
                }
            }
        }
    }

    func finishTx(epoch: Int64, turn: Int64) {
        guard activeTxEpoch == epoch, activeTxTurn == turn, !txFinishing else { return }
        txFinishing = true
        guard let context = txContext else { return }

        context.stopAccepting()
        stopCaptureEngine()

        if txReadySent {
            enqueueFinishOnWorker(context: context)
        }
    }

    func play(epoch: Int64, turn: Int64, rate: Int32, pcm: KotlinByteArray) {
        guard rate > 0 else {
            controller?.audioFailed(epoch: epoch, turn: turn, reason: "Invalid playback sample rate")
            return
        }
        let byteCount = Int(pcm.size)
        guard byteCount >= 2 else { return }

        if activeRxEpoch != epoch || activeRxTurn != turn {
            cancelRxInternal()
            rxTicket &+= 1
            activeRxEpoch = epoch
            activeRxTurn = turn
            rxLedger = RxPlaybackLedger()
        }

        if activeTxEpoch == nil {
            guard configureAudioSession(forRecording: false) else {
                failActiveRx(ticket: rxTicket, epoch: epoch, turn: turn, reason: "Failed to configure audio session for playback")
                return
            }
        }

        guard ensurePlayEngine(sampleRate: Double(rate)) else {
            failActiveRx(ticket: rxTicket, epoch: epoch, turn: turn, reason: "Failed to start playback engine")
            return
        }

        guard let ledger = rxLedger else {
            failActiveRx(ticket: rxTicket, epoch: epoch, turn: turn, reason: "Playback ledger unavailable")
            return
        }
        guard let format = playFormat, let node = playerNode else {
            failActiveRx(ticket: rxTicket, epoch: epoch, turn: turn, reason: "Playback node unavailable")
            return
        }

        let sampleCount = byteCount / 2
        guard ledger.reserve(frames: sampleCount, sampleRate: rate) else {
            failActiveRx(ticket: rxTicket, epoch: epoch, turn: turn, reason: "Playback queue overload")
            return
        }
        guard let buffer = AVAudioPCMBuffer(pcmFormat: format, frameCapacity: AVAudioFrameCount(sampleCount)),
              let channel = buffer.floatChannelData?[0] else {
            _ = ledger.completeBuffer(frames: sampleCount, sampleRate: rate)
            failActiveRx(ticket: rxTicket, epoch: epoch, turn: turn, reason: "Failed to allocate playback buffer")
            return
        }
        buffer.frameLength = AVAudioFrameCount(sampleCount)

        for i in 0..<sampleCount {
            let lo = UInt16(UInt8(bitPattern: pcm.get(index: Int32(i * 2))))
            let hi = UInt16(UInt8(bitPattern: pcm.get(index: Int32(i * 2 + 1))))
            let sample = Int16(bitPattern: lo | (hi << 8))
            channel[i] = Float(sample) / 32768.0
        }

        if !node.isPlaying {
            node.play()
        }
        node.scheduleBuffer(buffer, completionCallbackType: .dataPlayedBack) { [weak self] _ in
            guard ledger.completeBuffer(frames: sampleCount, sampleRate: rate) else { return }
            DispatchQueue.main.async { [weak self] in
                self?.onRxDrained(ledger: ledger, epoch: epoch, turn: turn)
            }
        }
    }

    func drain(epoch: Int64, turn: Int64) {
        if activeRxEpoch == epoch && activeRxTurn == turn {
            if let ledger = rxLedger, ledger.markEnded() {
                DispatchQueue.main.async { [weak self] in
                    self?.onRxDrained(ledger: ledger, epoch: epoch, turn: turn)
                }
            }
        } else if activeRxEpoch == nil {
            let gen = generation
            DispatchQueue.main.async { [weak self] in
                guard let self, self.generation == gen, self.activeRxEpoch == nil else { return }
                self.controller?.played(epoch: epoch, turn: turn)
            }
        }
    }

    func abort(epoch: Int64, turn: Int64) {
        if activeTxEpoch == epoch && activeTxTurn == turn {
            cancelTxInternal()
        }
        if activeRxEpoch == epoch && activeRxTurn == turn {
            cancelRxInternal()
        }
    }

    func stop() {
        generation &+= 1
        cancelTxInternal()
        cancelRxInternal()
        stopPlayEngine()
        deactivateAudioSession()
        workerQueue.async { [weak self] in
            guard let self else { return }
            self.destroyRvSessionOnWorker()
            self.destroyAiStreamOnWorker()
            self.aiAssetsPath = nil
        }
    }

    // MARK: - Tap & Worker Processing

    private func handleTapBuffer(_ buffer: AVAudioPCMBuffer, context: TxCapture) {
        let frameCount = Int(buffer.frameLength)
        let channelCount = Int(buffer.format.channelCount)
        guard frameCount > 0, channelCount > 0, let channelData = buffer.floatChannelData else { return }

        var mono = [Float](repeating: 0, count: frameCount)
        if channelCount == 1 {
            let src = channelData[0]
            for i in 0..<frameCount {
                mono[i] = src[i]
            }
        } else {
            let invChannels = 1.0 / Float(channelCount)
            for ch in 0..<channelCount {
                let src = channelData[ch]
                for i in 0..<frameCount {
                    mono[i] += src[i] * invChannels
                }
            }
        }

        switch context.queue.enqueue(mono) {
        case .enqueued(let wasEmpty):
            if wasEmpty {
                scheduleTxDrainOnWorker(context: context)
            }
        case .overloaded:
            DispatchQueue.main.async { [weak self] in
                self?.failActiveTx(ticket: context.ticket, epoch: context.epoch, turn: context.turn, reason: "Audio capture queue overload")
            }
        case .ignored:
            break
        }
    }

    private func scheduleTxDrainOnWorker(context: TxCapture) {
        workerQueue.async { [weak self] in
            guard let self else { return }
            while let samples = context.queue.dequeueOne() {
                self.processSamplesOnWorker(samples, context: context)
            }
        }
    }

    private func enqueueFinishOnWorker(context: TxCapture) {
        workerQueue.async { [weak self] in
            guard let self else { return }
            let remaining = context.queue.dequeueAll()
            for samples in remaining {
                self.processSamplesOnWorker(samples, context: context)
            }

            var finishSucceeded = true
            context.withOpen {
                if context.useAi, let stream = self.aiStream {
                    let box = OVEmitBox()
                    let ptr = Unmanaged.passUnretained(box).toOpaque()
                    let rc = openvoice_stream_finish(stream, ovEmitCallback, ptr)
                    if rc != 0 {
                        finishSucceeded = false
                        DispatchQueue.main.async { [weak self] in
                            self?.failActiveTx(ticket: context.ticket, epoch: context.epoch, turn: context.turn, reason: "OpenVoice stream finish failed (\(rc))")
                        }
                        return
                    }
                    if !box.data.isEmpty {
                        self.emitCapturedData(box.data, context: context)
                    }
                } else {
                    self.destroyRvSessionOnWorker()
                }
            }
            guard finishSucceeded else { return }

            DispatchQueue.main.async { [weak self] in
                guard let self, self.txContext === context, self.activeTxEpoch == context.epoch, self.activeTxTurn == context.turn else { return }
                self.clearTxState()
                self.controller?.finished(epoch: context.epoch, turn: context.turn)
            }
        }
    }

    private func processSamplesOnWorker(_ samples: [Float], context: TxCapture) {
        guard !samples.isEmpty else { return }
        context.withOpen {
            if context.useAi {
                guard let stream = aiStream else { return }
                var pcm16 = [Int16](repeating: 0, count: samples.count)
                for i in 0..<samples.count {
                    let clamped = max(-1.0, min(1.0, samples[i]))
                    pcm16[i] = Int16(clamped * 32767.0)
                }
                let box = OVEmitBox()
                let ctx = Unmanaged.passUnretained(box).toOpaque()
                let rc = pcm16.withUnsafeBufferPointer { buf -> Int32 in
                    guard let base = buf.baseAddress else { return -1 }
                    return openvoice_stream_push(stream, base, buf.count, ovEmitCallback, ctx)
                }
                if rc != 0 {
                    DispatchQueue.main.async { [weak self] in
                        self?.failActiveTx(ticket: context.ticket, epoch: context.epoch, turn: context.turn, reason: "OpenVoice stream push failed (\(rc))")
                    }
                    return
                }
                if !box.data.isEmpty {
                    self.emitCapturedData(box.data, context: context)
                }
            } else {
                guard let session = rvSession else { return }
                var output = [Float](repeating: 0, count: samples.count)
                samples.withUnsafeBufferPointer { inBuf in
                    output.withUnsafeMutableBufferPointer { outBuf in
                        guard let inBase = inBuf.baseAddress, let outBase = outBuf.baseAddress else { return }
                        rv_process(session, inBase, outBase, samples.count)
                    }
                }
                var data = Data(count: output.count * 2)
                data.withUnsafeMutableBytes { raw in
                    guard let dst = raw.bindMemory(to: UInt8.self).baseAddress else { return }
                    for i in 0..<output.count {
                        let clamped = max(-1.0, min(1.0, output[i]))
                        let s16 = Int16(clamped * 32767.0)
                        let u16 = UInt16(bitPattern: s16)
                        dst[i * 2] = UInt8(u16 & 0xFF)
                        dst[i * 2 + 1] = UInt8((u16 >> 8) & 0xFF)
                    }
                }
                if !data.isEmpty {
                    self.emitCapturedData(data, context: context)
                }
            }
        }
    }

    private func emitCapturedData(_ data: Data, context: TxCapture) {
        var offset = 0
        while offset < data.count {
            let end = min(offset + maxTxChunkBytes, data.count)
            let chunk = data.subdata(in: offset..<end)
            offset = end
            DispatchQueue.main.async { [weak self] in
                guard let self, self.txContext === context, self.activeTxEpoch == context.epoch, self.activeTxTurn == context.turn else { return }
                let kba = Self.toKotlinByteArray(chunk)
                self.controller?.captured(epoch: context.epoch, turn: context.turn, pcm: kba)
            }
        }
    }

    private static func toKotlinByteArray(_ data: Data) -> KotlinByteArray {
        let count = data.count
        let result = KotlinByteArray(size: Int32(count))
        data.withUnsafeBytes { raw in
            guard let base = raw.bindMemory(to: UInt8.self).baseAddress else { return }
            for i in 0..<count {
                result.set(index: Int32(i), value: Int8(bitPattern: base[i]))
            }
        }
        return result
    }

    // MARK: - Playback Helpers

    private func ensurePlayEngine(sampleRate: Double) -> Bool {
        if let engine = playEngine, let format = playFormat, format.sampleRate == sampleRate, engine.isRunning {
            return true
        }

        guard let newFormat = AVAudioFormat(
            commonFormat: .pcmFormatFloat32,
            sampleRate: sampleRate,
            channels: 1,
            interleaved: false
        ) else {
            return false
        }

        let engine = playEngine ?? AVAudioEngine()
        let node = playerNode ?? AVAudioPlayerNode()
        if playerNode == nil {
            engine.attach(node)
            playerNode = node
        }
        playEngine = engine

        node.stop()
        if engine.isRunning {
            engine.stop()
        }
        engine.disconnectNodeOutput(node)
        engine.connect(node, to: engine.mainMixerNode, format: newFormat)
        playFormat = newFormat

        do {
            engine.prepare()
            try engine.start()
            return true
        } catch {
            return false
        }
    }

    private func onRxDrained(ledger: RxPlaybackLedger, epoch: Int64, turn: Int64) {
        guard rxLedger === ledger, activeRxEpoch == epoch, activeRxTurn == turn else { return }
        clearRxState()
        controller?.played(epoch: epoch, turn: turn)
    }

    private func stopPlayEngine() {
        playerNode?.stop()
        playEngine?.stop()
        playerNode = nil
        playEngine = nil
        playFormat = nil
    }

    // MARK: - TX/RX Cleanup

    private func stopCaptureEngine() {
        if captureTapInstalled {
            captureEngine?.inputNode.removeTap(onBus: 0)
            captureTapInstalled = false
        }
        captureEngine?.stop()
        captureEngine = nil
    }

    private func clearTxState() {
        txContext?.close()
        txContext = nil
        activeTxEpoch = nil
        activeTxTurn = nil
        txFinishing = false
        txReadySent = false
        if activeRxEpoch == nil {
            deactivateAudioSession()
        }
    }

    private func clearRxState() {
        rxLedger?.abort()
        rxLedger = nil
        activeRxEpoch = nil
        activeRxTurn = nil
        stopPlayEngine()
        if activeTxEpoch == nil {
            deactivateAudioSession()
        }
    }

    private func cancelTxInternal() {
        txTicket &+= 1
        stopCaptureEngine()
        clearTxState()
        workerQueue.async { [weak self] in
            self?.destroyRvSessionOnWorker()
            if let stream = self?.aiStream {
                openvoice_stream_abort(stream)
            }
        }
    }

    private func cancelRxInternal() {
        rxTicket &+= 1
        playerNode?.stop()
        clearRxState()
    }

    private func failActiveTx(ticket: UInt64, epoch: Int64, turn: Int64, reason: String) {
        guard txTicket == ticket, activeTxEpoch == epoch, activeTxTurn == turn else { return }
        cancelTxInternal()
        controller?.audioFailed(epoch: epoch, turn: turn, reason: reason)
    }

    private func failActiveRx(ticket: UInt64, epoch: Int64, turn: Int64, reason: String) {
        guard rxTicket == ticket, activeRxEpoch == epoch, activeRxTurn == turn else { return }
        cancelRxInternal()
        controller?.audioFailed(epoch: epoch, turn: turn, reason: reason)
    }

    // MARK: - Native OpenVoice / DSP Helpers

    private func ensureAiStreamOnWorker() -> (available: Bool, reason: String) {
        if aiStream != nil {
            return (true, "")
        }
        for path in candidateOpenVoicePaths() {
            var stream: OpaquePointer?
            let rc = openvoice_stream_create(path, &stream)
            if rc == 0, let created = stream {
                aiStream = created
                aiAssetsPath = path
                return (true, "")
            }
            if let created = stream {
                openvoice_stream_destroy(created)
            }
        }
        return (false, "OpenVoice assets unavailable")
    }

    private func candidateOpenVoicePaths() -> [String] {
        guard let resourceURL = Bundle.main.resourceURL else { return [] }
        let path = resourceURL.appendingPathComponent("OpenVoice").path
        return FileManager.default.fileExists(atPath: path) ? [path] : []
    }

    private func beginOpenVoiceStream(stream: OpaquePointer, nativeVoice: String, inputRate: Int) -> Bool {
        openvoice_stream_begin(stream, nativeVoice, Int32(inputRate)) == 0
    }

    private func destroyRvSessionOnWorker() {
        if let rv = rvSession {
            rv_destroy(rv)
            rvSession = nil
        }
    }

    private func destroyAiStreamOnWorker() {
        if let ai = aiStream {
            openvoice_stream_abort(ai)
            openvoice_stream_destroy(ai)
            aiStream = nil
        }
    }

    private func voiceConfiguration(_ name: String) -> (useAi: Bool, openVoiceName: String?, rvRole: RVRole)? {
        switch name {
        case "UNCLE": return (false, nil, RV_UNCLE)
        case "GIRL": return (false, nil, RV_GIRL)
        case "ANNOUNCER": return (false, nil, RV_ANNOUNCER)
        case "VOICE_A": return (true, "voiceA", RV_UNCLE)
        case "VOICE_B": return (true, "voiceB", RV_UNCLE)
        case "VOICE_C": return (true, "voiceC", RV_UNCLE)
        default: return nil
        }
    }

    // MARK: - AVAudioSession & Notifications

    private func configureAudioSession(forRecording: Bool) -> Bool {
        if sessionActive && sessionConfiguredForRecord == forRecording {
            return true
        }
        if sessionActive && sessionConfiguredForRecord && !forRecording {
            return true
        }
        let session = AVAudioSession.sharedInstance()
        transitioningSession = true
        defer { transitioningSession = false }
        do {
            if forRecording {
                try session.setCategory(.playAndRecord, mode: .default, options: [.defaultToSpeaker, .allowBluetooth])
            } else {
                try session.setCategory(.playback, mode: .default, options: [])
            }
            try session.setActive(true)
            sessionConfiguredForRecord = forRecording
            sessionActive = true
            return true
        } catch {
            return false
        }
    }

    private func deactivateAudioSession() {
        guard sessionActive else { return }
        transitioningSession = true
        try? AVAudioSession.sharedInstance().setActive(false, options: .notifyOthersOnDeactivation)
        transitioningSession = false
        sessionActive = false
        sessionConfiguredForRecord = false
    }

    private func installObservers() {
        let center = NotificationCenter.default
        observers.append(center.addObserver(forName: AVAudioSession.interruptionNotification, object: nil, queue: .main) { [weak self] note in
            self?.handleInterruption(note)
        })
        observers.append(center.addObserver(forName: AVAudioSession.routeChangeNotification, object: nil, queue: .main) { [weak self] note in
            self?.handleRouteChange(note)
        })
        observers.append(center.addObserver(forName: AVAudioSession.mediaServicesWereResetNotification, object: nil, queue: .main) { [weak self] _ in
            self?.handleMediaReset()
        })
    }

    private func handleInterruption(_ note: Notification) {
        guard let raw = note.userInfo?[AVAudioSessionInterruptionTypeKey] as? UInt,
              let type = AVAudioSession.InterruptionType(rawValue: raw),
              type == .began else { return }
        abortActiveTurnsForSystemEvent(reason: "Audio interrupted")
    }

    private func handleRouteChange(_ note: Notification) {
        guard !transitioningSession else { return }
        guard let raw = note.userInfo?[AVAudioSessionRouteChangeReasonKey] as? UInt,
              let reason = AVAudioSession.RouteChangeReason(rawValue: raw) else { return }
        if reason == .oldDeviceUnavailable || reason == .newDeviceAvailable {
            abortActiveTurnsForSystemEvent(reason: "Audio route changed")
        }
    }

    private func handleMediaReset() {
        abortActiveTurnsForSystemEvent(reason: "Audio services reset")
    }

    private func abortActiveTurnsForSystemEvent(reason: String) {
        let tx = activeTxEpoch.flatMap { e in activeTxTurn.map { (e, $0) } }
        let rx = activeRxEpoch.flatMap { e in activeRxTurn.map { (e, $0) } }
        if let (epoch, turn) = tx {
            cancelTxInternal()
            controller?.audioFailed(epoch: epoch, turn: turn, reason: reason)
        }
        if let (epoch, turn) = rx {
            cancelRxInternal()
            controller?.audioFailed(epoch: epoch, turn: turn, reason: reason)
        }
        stopPlayEngine()
        deactivateAudioSession()
    }
}
