import AVFoundation
import MetalKit
import ODAIKitDemo

@MainActor
final class PlaybackEnhancementMetalRenderer: NSObject, MTKViewDelegate {
  private final class SDKSpatialSession {
    let client: FrameSRClient
    var isProbing = false
    var closeRequested = false
    var isClosed = false
    var preference: BackendPreferenceExplicit?
    var backendId: String?

    init(client: FrameSRClient) {
      self.client = client
    }

    func requestClose() {
      preference = nil
      backendId = nil
      closeRequested = true
      if !isProbing {
        performCloseIfNeeded()
      }
    }

    func performCloseIfNeeded() {
      guard closeRequested, !isProbing, !isClosed else { return }
      isClosed = true
      client.close { _ in }
    }
  }

  private final class SDKFrameLease {
    let frame: any FrameBuffer
    let backendId: String
    private var released = false

    init(frame: any FrameBuffer, backendId: String) {
      self.frame = frame
      self.backendId = backendId
    }

    func pixelBuffer() -> CVPixelBuffer? {
      guard !released,
        let pointer = IosPlaybackFrameBridgeKt.borrowIosPlaybackOutputPixelBuffer(frame: frame)
      else { return nil }
      return Unmanaged<CVPixelBuffer>.fromOpaque(pointer).takeUnretainedValue()
    }

    deinit {
      if !released {
        released = true
        frame.release()
      }
    }
  }

  private struct PendingDraw {
    let pixelBuffer: CVPixelBuffer
    let luma: UHSRLuma?
    let sdkLease: SDKFrameLease?
    let requested: Bool
    let fallbackDetail: String?
    let epoch: UInt64
  }

  let view: MTKView
  private let queue: MTLCommandQueue
  private let pipeline: MTLRenderPipelineState
  private let bgraPipeline: MTLRenderPipelineState
  private let cache: CVMetalTextureCache
  private var engines: [UHRealtimeSRBackend: UHPlayerSuperResolution] = [:]
  private var sdkSession: SDKSpatialSession?
  private var epoch: UInt64 = 0
  private var preparationEpoch: UInt64 = 0
  private var preparedSize: String?
  private var preparingSize: String?
  private var choice = UHPlayerFrameChoice()
  private var lastFrame: (CVPixelBuffer, CMTime)?
  private var lastPresented = 0.0
  private var outstanding = 0
  private var pendingDraw: PendingDraw?
  private(set) var selected: DemoRealtimeSRMode = .original
  private(set) var presented: DemoRealtimeSRMode?
  private(set) var fallback = false
  private(set) var status = "选择 BT.709 SDR 视频以体验 2× 超分"
  var supported: [DemoRealtimeSRMode] {
    var modes: [DemoRealtimeSRMode] = [.original, .auto_]
    if sdkSession?.preference != nil {
      modes.append(.spatial)
    }
    if engines[.cunny] != nil {
      modes.append(.cunny)
    }
    if engines[.system] != nil {
      modes.append(.system)
    }
    return modes
  }

  init?(device: MTLDevice? = MTLCreateSystemDefaultDevice()) {
    guard let device, let library = device.makeDefaultLibrary(),
      let queue = device.makeCommandQueue()
    else { return nil }
    let d = MTLRenderPipelineDescriptor()
    d.vertexFunction = library.makeFunction(name: "playbackVertex")
    d.fragmentFunction = library.makeFunction(name: "playbackFragment")
    d.colorAttachments[0].pixelFormat = .bgra8Unorm
    let bgraDesc = MTLRenderPipelineDescriptor()
    bgraDesc.vertexFunction = library.makeFunction(name: "playbackVertex")
    bgraDesc.fragmentFunction = library.makeFunction(name: "playbackBgraFragment")
    bgraDesc.colorAttachments[0].pixelFormat = .bgra8Unorm
    guard let pipeline = try? device.makeRenderPipelineState(descriptor: d),
      let bgraPipeline = try? device.makeRenderPipelineState(descriptor: bgraDesc)
    else { return nil }
    var cache: CVMetalTextureCache?
    guard CVMetalTextureCacheCreate(nil, nil, device, nil, &cache) == kCVReturnSuccess, let cache
    else { return nil }
    self.queue = queue
    self.pipeline = pipeline
    self.bgraPipeline = bgraPipeline
    self.cache = cache
    view = MTKView(frame: .zero, device: device)
    super.init()
    view.colorPixelFormat = .bgra8Unorm
    view.isPaused = true
    view.enableSetNeedsDisplay = false
    view.framebufferOnly = true
    view.clearColor = MTLClearColorMake(0, 0, 0, 1)
    view.delegate = self
    view.accessibilityIdentifier = "playback-preview"
    view.isAccessibilityElement = true
  }
  func select(_ mode: DemoRealtimeSRMode) -> Bool {
    guard supported.contains(mode) else { return false }
    selected = mode
    invalidate()
    if let f = lastFrame { render(f.0, pts: f.1) }
    return true
  }
  func clear() {
    detachSDKSession()
    invalidate()
    lastFrame = nil
    selected = .original
    engines.removeAll()
    preparationEpoch &+= 1
    preparedSize = nil
    preparingSize = nil
    view.isHidden = true
  }
  func invalidate() {
    epoch &+= 1
    choice.reset(deadline: 0)
    presented = nil
    fallback = false
  }
  private func detachSDKSession() {
    guard let session = sdkSession else { return }
    sdkSession = nil
    session.requestClose()
  }
  private func ensureSDKSpatialSession() {
    guard sdkSession == nil else { return }
    let session = SDKSpatialSession(
      client: IosPlaybackFrameBridgeKt.createIosPlaybackFrameSRClient())
    session.isProbing = true
    sdkSession = session
    session.client.listBackends { [weak self] backends, error in
      DispatchQueue.main.async {
        if session.closeRequested {
          session.isProbing = false
          session.performCloseIfNeeded()
          return
        }
        guard let self, self.sdkSession === session else {
          session.isProbing = false
          session.requestClose()
          return
        }
        guard error == nil,
          let spatialInfo = backends?.first(where: { $0.engineFamily == "spatial" })
        else {
          session.isProbing = false
          return
        }
        let preference = BackendPreferenceExplicit(
          id: spatialInfo.backendId, fallback: FallbackPolicy.strict)
        session.client.isAvailable(preference: preference) { [weak self] available, error in
          DispatchQueue.main.async {
            session.isProbing = false
            if session.closeRequested {
              session.performCloseIfNeeded()
              return
            }
            guard let self, self.sdkSession === session else {
              session.requestClose()
              return
            }
            if error == nil, available?.boolValue == true {
              session.preference = preference
              session.backendId = spatialInfo.backendId
            }
          }
        }
      }
    }
  }
  private func prepare(_ width: Int, _ height: Int) {
    guard preparedSize != "\(width)x\(height)", preparingSize != "\(width)x\(height)",
      let device = view.device
    else { return }
    preparingSize = "\(width)x\(height)"
    let token = preparationEpoch
    DispatchQueue.global(qos: .userInitiated).async { [weak self] in
      var r: [UHRealtimeSRBackend: UHPlayerSuperResolution] = [:]
      if let lib = device.makeDefaultLibrary() {
        r[.cunny] = UHPlayerSuperResolution(
          library: lib, width: width, height: height, backend: .cunny)
      }
      r[.system] = UHPlayerSuperResolution.automatic(
        device: device, compatibilityLibrary: nil, width: width, height: height)
      DispatchQueue.main.async {
        guard let self, self.preparationEpoch == token else { return }
        self.engines = r
        self.preparedSize = "\(width)x\(height)"
        self.preparingSize = nil
      }
    }
  }
  func render(_ buffer: CVPixelBuffer, pts: CMTime) {
    choice.reset(deadline: 0)
    guard accepts(buffer) else {
      lastFrame = nil
      useSystemOriginal("片源不是 540p/1080p BT.709 full-range NV12", requested: selected != .original)
      return
    }
    lastFrame = (buffer, pts)
    let w = CVPixelBufferGetWidth(buffer)
    let h = CVPixelBufferGetHeight(buffer)
    prepare(w, h)
    ensureSDKSpatialSession()
    let token = epoch
    if selected == .original {
      draw(buffer, luma: nil, sdkLease: nil, requested: false, epoch: token)
      return
    }
    if selected == .spatial {
      if let session = sdkSession, let preference = session.preference,
        let expectedBackendId = session.backendId
      {
        renderSDKSpatial(
          buffer, pts: pts, session: session, preference: preference,
          expectedBackendId: expectedBackendId, epoch: token)
      } else {
        draw(buffer, luma: nil, sdkLease: nil, requested: true, epoch: token)
      }
      return
    }
    if selected == .auto_, engines[.system] == nil, let session = sdkSession,
      let preference = session.preference, let expectedBackendId = session.backendId
    {
      renderSDKSpatial(
        buffer, pts: pts, session: session, preference: preference,
        expectedBackendId: expectedBackendId, epoch: token)
      return
    }
    let engine: UHPlayerSuperResolution? =
      selected == .auto_
      ? (engines[.system] ?? engines[.cunny])
      : selected.backend.flatMap { engines[$0] }
    guard let engine, engine.accepts(buffer) else {
      draw(buffer, luma: nil, sdkLease: nil, requested: true, epoch: token)
      return
    }
    let deadline = CACurrentMediaTime() + 0.018
    choice.reset(deadline: deadline)
    choice.attempt()
    choice.didSubmit()
    let generation = choice.generation
    guard
      engine.startFrame(
        buffer, pts: pts, deadline: deadline,
        completion: { [weak self] luma in
          guard let self, self.epoch == token,
            let use = self.choice.resolve(
              generation, now: CACurrentMediaTime(), hasTexture: luma != nil)
          else { return }
          self.draw(buffer, luma: use ? luma : nil, sdkLease: nil, requested: true, epoch: token)
        })
    else {
      _ = choice.resolve(generation, now: CACurrentMediaTime(), hasTexture: false)
      draw(buffer, luma: nil, sdkLease: nil, requested: true, epoch: token)
      return
    }
    DispatchQueue.main.asyncAfter(deadline: .now() + 0.018) { [weak self] in
      guard let self, self.epoch == token,
        self.choice.resolve(generation, now: CACurrentMediaTime(), hasTexture: false) != nil
      else { return }
      self.draw(buffer, luma: nil, sdkLease: nil, requested: true, epoch: token)
    }
  }
  private func renderSDKSpatial(
    _ buffer: CVPixelBuffer, pts: CMTime, session: SDKSpatialSession,
    preference: BackendPreferenceExplicit, expectedBackendId: String, epoch token: UInt64
  ) {
    let scaled = CMTimeConvertScale(pts, timescale: 1_000_000_000, method: .default)
    let timestampNs: Int64 = scaled.isNumeric ? max(0, scaled.value) : 0
    let inputFrame = IosPlaybackFrameBridgeKt.wrapIosPlaybackFrame(
      pixelBuffer: Unmanaged.passUnretained(buffer).toOpaque(), timestampNs: timestampNs)
    defer { inputFrame.release() }
    let support = session.client.diagnose(frame: inputFrame, preference: preference)
    if !(support is FrameSupportSupported) {
      let detail = (support as? FrameSupportUnsupported)?.detail
      draw(
        buffer, luma: nil, sdkLease: nil, requested: true, fallbackDetail: detail, epoch: token)
      return
    }
    let deadline = CACurrentMediaTime() + 0.018
    choice.reset(deadline: deadline)
    choice.attempt()
    choice.didSubmit()
    let generation = choice.generation
    let accepted = session.client.submit(
      frame: inputFrame, preference: preference, timeoutMs: 18,
      generation: Int64(bitPattern: token)
    ) { [weak self] result -> Void in
      let rawLease = result.output.map {
        SDKFrameLease(frame: $0, backendId: result.actualBackendId ?? "")
      }
      let lease =
        !result.fellBack && result.actualBackendId == expectedBackendId
        ? rawLease
        : nil
      DispatchQueue.main.async {
        guard let self, self.epoch == token, self.sdkSession === session,
          let use = self.choice.resolve(
            generation, now: CACurrentMediaTime(), hasTexture: lease != nil)
        else { return }
        self.draw(buffer, luma: nil, sdkLease: use ? lease : nil, requested: true, epoch: token)
      }
    }
    guard accepted else {
      _ = choice.resolve(generation, now: CACurrentMediaTime(), hasTexture: false)
      draw(buffer, luma: nil, sdkLease: nil, requested: true, epoch: token)
      return
    }
    DispatchQueue.main.asyncAfter(deadline: .now() + 0.018) { [weak self] in
      guard let self, self.epoch == token, self.sdkSession === session,
        self.choice.resolve(generation, now: CACurrentMediaTime(), hasTexture: false) != nil
      else { return }
      self.draw(buffer, luma: nil, sdkLease: nil, requested: true, epoch: token)
    }
  }
  private func accepts(_ pb: CVPixelBuffer) -> Bool {
    let w = CVPixelBufferGetWidth(pb)
    let h = CVPixelBufferGetHeight(pb)
    guard (w == 960 && h == 540) || (w == 1920 && h == 1080), CVPixelBufferGetPlaneCount(pb) == 2,
      CVPixelBufferGetPixelFormatType(pb) == kCVPixelFormatType_420YpCbCr8BiPlanarFullRange
    else { return false }
    return [
      (kCVImageBufferColorPrimariesKey, kCVImageBufferColorPrimaries_ITU_R_709_2),
      (kCVImageBufferYCbCrMatrixKey, kCVImageBufferYCbCrMatrix_ITU_R_709_2),
      (kCVImageBufferTransferFunctionKey, kCVImageBufferTransferFunction_ITU_R_709_2),
    ].allSatisfy { (CVBufferCopyAttachment(pb, $0.0, nil) as? String) == $0.1 as String }
  }
  private func draw(
    _ pb: CVPixelBuffer, luma: UHSRLuma?, sdkLease: SDKFrameLease?, requested: Bool,
    fallbackDetail: String? = nil, epoch token: UInt64
  ) {
    guard token == epoch else { return }
    pendingDraw = PendingDraw(
      pixelBuffer: pb, luma: luma, sdkLease: sdkLease, requested: requested,
      fallbackDetail: fallbackDetail, epoch: token)
    view.draw()
    pendingDraw = nil
  }
  func mtkView(_ view: MTKView, drawableSizeWillChange size: CGSize) {}
  func draw(in view: MTKView) {
    guard let draw = pendingDraw, draw.epoch == epoch else { return }
    let pb = draw.pixelBuffer
    let luma = draw.luma
    let requested = draw.requested
    let fallbackDetail = draw.fallbackDetail
    let token = draw.epoch
    guard outstanding < 3, let drawable = view.currentDrawable,
      let pass = view.currentRenderPassDescriptor, let command = queue.makeCommandBuffer()
    else {
      useSystemOriginal("Metal 提交暂不可用", requested: requested)
      return
    }
    let w = CVPixelBufferGetWidth(pb)
    let h = CVPixelBufferGetHeight(pb)
    let dw = Double(drawable.texture.width)
    let dh = Double(drawable.texture.height)
    let scale = min(dw / Double(w), dh / Double(h))
    let viewport = MTLViewport(
      originX: (dw - Double(w) * scale) / 2,
      originY: (dh - Double(h) * scale) / 2, width: Double(w) * scale,
      height: Double(h) * scale, znear: 0, zfar: 1)
    var bgraCVTex: CVMetalTexture?
    var bgraMetalTex: MTLTexture?
    var activeLease: SDKFrameLease?
    if let lease = draw.sdkLease, let outPB = lease.pixelBuffer() {
      let ow = CVPixelBufferGetWidth(outPB)
      let oh = CVPixelBufferGetHeight(outPB)
      var tex: CVMetalTexture?
      if CVMetalTextureCacheCreateTextureFromImage(
        nil, cache, outPB, nil, .bgra8Unorm, ow, oh, 0, &tex) == kCVReturnSuccess,
        let tex, let mtlTex = CVMetalTextureGetTexture(tex)
      {
        bgraCVTex = tex
        bgraMetalTex = mtlTex
        activeLease = lease
      }
    }
    var y: CVMetalTexture?
    var uv: CVMetalTexture?
    let presentedMode: DemoRealtimeSRMode
    let backendLabel: String
    let isOriginal: Bool
    let latchedSession: SDKSpatialSession?
    let latchedBackendId: String?
    if let bgraMetalTex, let activeLease {
      guard let enc = command.makeRenderCommandEncoder(descriptor: pass) else {
        useSystemOriginal("视频纹理暂不可用", requested: requested)
        return
      }
      enc.setRenderPipelineState(bgraPipeline)
      enc.setViewport(viewport)
      enc.setFragmentTexture(bgraMetalTex, index: 0)
      enc.drawPrimitives(type: .triangleStrip, vertexStart: 0, vertexCount: 4)
      enc.endEncoding()
      presentedMode = .spatial
      backendLabel = UHRealtimeSRBackend.spatial.rawValue
      isOriginal = false
      latchedSession = sdkSession
      latchedBackendId = activeLease.backendId
    } else {
      guard
        CVMetalTextureCacheCreateTextureFromImage(nil, cache, pb, nil, .r8Unorm, w, h, 0, &y)
          == kCVReturnSuccess,
        CVMetalTextureCacheCreateTextureFromImage(
          nil, cache, pb, nil, .rg8Unorm, w / 2, h / 2, 1, &uv) == kCVReturnSuccess, let y, let uv,
        let yt = CVMetalTextureGetTexture(y), let uvt = CVMetalTextureGetTexture(uv),
        let enc = command.makeRenderCommandEncoder(descriptor: pass)
      else {
        useSystemOriginal("视频纹理暂不可用", requested: requested)
        return
      }
      enc.setRenderPipelineState(pipeline)
      enc.setViewport(viewport)
      enc.setFragmentTexture(luma?.texture ?? yt, index: 0)
      enc.setFragmentTexture(uvt, index: 1)
      enc.drawPrimitives(type: .triangleStrip, vertexStart: 0, vertexCount: 4)
      enc.endEncoding()
      let backend = luma?.backend ?? .original
      presentedMode = backend.mode
      backendLabel = backend.rawValue
      isOriginal = backend == .original
      latchedSession = nil
      latchedBackendId = nil
    }
    view.isHidden = false
    outstanding += 1
    #if !targetEnvironment(simulator)
      drawable.addPresentedHandler { [weak self] d in
        DispatchQueue.main.async {
          guard let self, self.epoch == token, d.presentedTime > 0,
            d.presentedTime > self.lastPresented
          else { return }
          if let latchedBackendId,
            self.sdkSession !== latchedSession || self.sdkSession?.backendId != latchedBackendId
          {
            return
          }
          self.lastPresented = d.presentedTime
          self.presented = presentedMode
          self.fallback = requested && isOriginal
          let reason = fallbackDetail ?? "超时/忙时逐帧回退"
          self.status = self.fallback ? "实际上屏：原画（\(reason)）" : "实际上屏：\(backendLabel)"
        }
      }
    #endif
    command.addCompletedHandler { [weak self] command in
      withExtendedLifetime((pb, y, uv, luma, bgraCVTex, activeLease)) {}
      DispatchQueue.main.async {
        guard let self else { return }
        self.outstanding -= 1
        guard self.epoch == token else { return }
        guard command.status == .completed else {
          self.useSystemOriginal("Metal 渲染失败", requested: requested)
          return
        }
        #if targetEnvironment(simulator)
          self.fallback = requested && isOriginal
          let detailSuffix = (self.fallback ? fallbackDetail : nil).map { "（\($0)）" } ?? ""
          self.status = "模拟器渲染：\(backendLabel)\(detailSuffix)；系统不提供上屏确认"
        #endif
      }
    }
    command.present(drawable)
    command.commit()
  }
  private func useSystemOriginal(_ reason: String, requested: Bool) {
    invalidate()
    view.isHidden = true
    fallback = requested
    status = "系统原画播放：\(reason)；无上屏确认"
  }
}
extension DemoRealtimeSRMode {
  fileprivate var backend: UHRealtimeSRBackend? {
    switch self {
    case .system: return .system
    case .spatial: return .spatial
    case .cunny: return .cunny
    default: return nil
    }
  }
}
extension UHRealtimeSRBackend {
  fileprivate var mode: DemoRealtimeSRMode {
    switch self {
    case .system: return .system
    case .spatial: return .spatial
    case .cunny: return .cunny
    default: return .original
    }
  }
}
