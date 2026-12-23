import AVFoundation
import MetalKit
import ODAIKitDemo

@MainActor
final class PlaybackEnhancementMetalRenderer: NSObject, MTKViewDelegate {
  private static let backendSpecs: [(backendId: String, label: String)] = [
    (RealtimeSRBackends.shared.SPATIAL, "Spatial (Metal)"),
    (RealtimeSRBackends.shared.CUNNY, "CuNNy"),
    (RealtimeSRBackends.shared.SYSTEM, "VideoToolbox"),
  ]

  static var unavailableBackends: [DemoPlaybackBackend] {
    backendSpecs.map {
      DemoPlaybackBackend(backendId: $0.backendId, label: $0.label, available: false)
    }
  }

  private final class SDKBackendChoice {
    let backendId: String
    let label: String
    let preference: BackendPreferenceExplicit

    init(backendId: String, label: String) {
      self.backendId = backendId
      self.label = label
      self.preference = BackendPreferenceExplicit(
        id: backendId, fallback: FallbackPolicy.strict)
    }
  }

  private final class SDKPlaybackSession {
    let client: FrameSRClient
    let width: Int
    let height: Int
    var isProbing = false
    var pendingProbes = 0
    var closeRequested = false
    var isClosed = false
    var availableChoices: [String: SDKBackendChoice] = [:]

    init(client: FrameSRClient, width: Int, height: Int) {
      self.client = client
      self.width = width
      self.height = height
    }

    func requestClose() {
      availableChoices = [:]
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
    let sdkLease: SDKFrameLease?
    let requested: Bool
    let fallbackDetail: String?
    let epoch: UInt64
  }

  let view: MTKView
  private let device: MTLDevice
  private let queue: MTLCommandQueue
  private let pipeline: MTLRenderPipelineState
  private let bgraPipeline: MTLRenderPipelineState
  private let cache: CVMetalTextureCache
  private var sdkSession: SDKPlaybackSession?
  private var epoch: UInt64 = 0
  private var choice = UHPlayerFrameChoice()
  private var lastFrame: (CVPixelBuffer, CMTime)?
  private var lastPresented = 0.0
  private var outstanding = 0
  private var pendingDraw: PendingDraw?
  private(set) var selectedBackendId: String?
  private(set) var presentation: DemoPlaybackPresentation?
  private(set) var fallback = false
  private(set) var status = "选择 BT.709 SDR 视频以体验 2× 超分"
  var availableBackends: [DemoPlaybackBackend] {
    Self.backendSpecs.map {
      DemoPlaybackBackend(
        backendId: $0.backendId, label: $0.label,
        available: sdkSession?.availableChoices[$0.backendId] != nil)
    }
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
    self.device = device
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
  func select(_ backendId: String?) -> Bool {
    if let backendId {
      guard sdkSession?.availableChoices[backendId] != nil else { return false }
    }
    selectedBackendId = backendId
    invalidate()
    if let f = lastFrame { render(f.0, pts: f.1) }
    return true
  }
  func clear() {
    detachSDKSession()
    invalidate()
    lastFrame = nil
    selectedBackendId = nil
    view.isHidden = true
  }
  func invalidate() {
    epoch &+= 1
    choice.reset(deadline: 0)
    presentation = nil
    fallback = false
  }
  private func detachSDKSession() {
    guard let session = sdkSession else { return }
    sdkSession = nil
    session.requestClose()
  }
  private func ensureSDKSession(width: Int, height: Int) {
    if let existing = sdkSession {
      if existing.width == width && existing.height == height { return }
      detachSDKSession()
      invalidate()
    }
    let session = SDKPlaybackSession(
      client: IosPlaybackFrameBridgeKt.createIosPlaybackFrameSRClient(extras: []),
      width: width, height: height)
    session.isProbing = true
    sdkSession = session
    session.client.availableBackends { [weak self] backends, error in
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
        guard error == nil, let backends else {
          session.isProbing = false
          session.performCloseIfNeeded()
          return
        }
        let availableIds = Set(backends.map(\.backendId))
        let candidates = Self.backendSpecs.compactMap { spec in
          availableIds.contains(spec.backendId)
            ? SDKBackendChoice(backendId: spec.backendId, label: spec.label)
            : nil
        }
        guard !candidates.isEmpty else {
          session.isProbing = false
          session.performCloseIfNeeded()
          return
        }
        session.pendingProbes = candidates.count
        for candidate in candidates {
          session.client.isAvailable(preference: candidate.preference) { [weak self] available, error in
            DispatchQueue.main.async {
              session.pendingProbes -= 1
              if session.pendingProbes == 0 {
                session.isProbing = false
              }
              if session.closeRequested {
                session.performCloseIfNeeded()
                return
              }
              guard let self, self.sdkSession === session else {
                session.requestClose()
                return
              }
              if error == nil, available?.boolValue == true {
                session.availableChoices[candidate.backendId] = candidate
              }
            }
          }
        }
      }
    }
  }
  func render(_ buffer: CVPixelBuffer, pts: CMTime) {
    choice.reset(deadline: 0)
    guard accepts(buffer) else {
      detachSDKSession()
      lastFrame = nil
      useSystemOriginal(
        "片源不是 540p/1080p BT.709 full-range NV12", requested: selectedBackendId != nil)
      return
    }
    lastFrame = (buffer, pts)
    ensureSDKSession(width: CVPixelBufferGetWidth(buffer), height: CVPixelBufferGetHeight(buffer))
    let token = epoch
    guard let backendId = selectedBackendId else {
      draw(buffer, sdkLease: nil, requested: false, epoch: token)
      return
    }
    guard let session = sdkSession, let selected = session.availableChoices[backendId] else {
      draw(buffer, sdkLease: nil, requested: true, epoch: token)
      return
    }
    renderSDKBackend(
      buffer, pts: pts, session: session, selected: selected, epoch: token)
  }
  private func renderSDKBackend(
    _ buffer: CVPixelBuffer, pts: CMTime, session: SDKPlaybackSession,
    selected: SDKBackendChoice, epoch token: UInt64
  ) {
    let scaled = CMTimeConvertScale(pts, timescale: 1_000_000_000, method: .default)
    let timestampNs: Int64 = scaled.isNumeric ? max(0, scaled.value) : 0
    let inputFrame = IosPlaybackFrameBridgeKt.wrapIosPlaybackFrame(
      pixelBuffer: Unmanaged.passUnretained(buffer).toOpaque(), timestampNs: timestampNs)
    defer { inputFrame.release() }
    let support = session.client.diagnose(frame: inputFrame, preference: selected.preference)
    if !(support is FrameSupportSupported) {
      let detail = (support as? FrameSupportUnsupported)?.detail
      draw(
        buffer, sdkLease: nil, requested: true, fallbackDetail: detail, epoch: token)
      return
    }
    let deadline = CACurrentMediaTime() + 0.018
    choice.reset(deadline: deadline)
    choice.attempt()
    let generation = choice.generation
    let expectedBackendId = selected.backendId
    let accepted = session.client.submit(
      frame: inputFrame, preference: selected.preference, timeoutMs: 18,
      generation: Int64(bitPattern: token)
    ) { [weak self] result -> Void in
      let lease = result.output.map {
        SDKFrameLease(frame: $0, backendId: expectedBackendId)
      }
      let eligible = !result.fellBack && result.actualBackendId == expectedBackendId
      DispatchQueue.main.async {
        guard let self, self.epoch == token, self.sdkSession === session,
          let use = self.choice.resolve(
            generation, now: CACurrentMediaTime(), hasTexture: eligible && lease != nil)
        else { return }
        self.draw(buffer, sdkLease: use ? lease : nil, requested: true, epoch: token)
      }
    }
    guard accepted else {
      _ = choice.resolve(generation, now: CACurrentMediaTime(), hasTexture: false)
      draw(buffer, sdkLease: nil, requested: true, epoch: token)
      return
    }
    choice.didSubmit()
    DispatchQueue.main.asyncAfter(deadline: .now() + 0.018) { [weak self] in
      guard let self, self.epoch == token, self.sdkSession === session,
        self.choice.resolve(generation, now: CACurrentMediaTime(), hasTexture: false) != nil
      else { return }
      self.draw(buffer, sdkLease: nil, requested: true, epoch: token)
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
    _ pb: CVPixelBuffer, sdkLease: SDKFrameLease?, requested: Bool,
    fallbackDetail: String? = nil, epoch token: UInt64
  ) {
    guard token == epoch else { return }
    pendingDraw = PendingDraw(
      pixelBuffer: pb, sdkLease: sdkLease, requested: requested,
      fallbackDetail: fallbackDetail, epoch: token)
    view.draw()
    pendingDraw = nil
  }
  func mtkView(_ view: MTKView, drawableSizeWillChange size: CGSize) {}
  func draw(in view: MTKView) {
    guard let draw = pendingDraw, draw.epoch == epoch else { return }
    let pb = draw.pixelBuffer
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
    let presentedBackendId: String?
    let backendLabel: String
    let latchedSession: SDKPlaybackSession?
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
      presentedBackendId = activeLease.backendId
      backendLabel =
        sdkSession?.availableChoices[activeLease.backendId]?.label ?? activeLease.backendId
      latchedSession = sdkSession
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
      enc.setFragmentTexture(yt, index: 0)
      enc.setFragmentTexture(uvt, index: 1)
      enc.drawPrimitives(type: .triangleStrip, vertexStart: 0, vertexCount: 4)
      enc.endEncoding()
      presentedBackendId = nil
      backendLabel = "original"
      latchedSession = nil
    }
    view.isHidden = false
    outstanding += 1
    #if !targetEnvironment(simulator)
      drawable.addPresentedHandler { [weak self] d in
        DispatchQueue.main.async {
          guard let self, self.epoch == token, d.presentedTime > 0,
            d.presentedTime > self.lastPresented
          else { return }
          if let presentedBackendId,
            self.sdkSession !== latchedSession
              || self.sdkSession?.availableChoices[presentedBackendId] == nil
          {
            return
          }
          self.lastPresented = d.presentedTime
          self.presentation = DemoPlaybackPresentation(backendId: presentedBackendId)
          self.fallback = requested && presentedBackendId == nil
          if presentedBackendId == nil {
            let reason = fallbackDetail ?? "超时/忙时逐帧回退"
            self.status = self.fallback ? "实际上屏：原画（\(reason)）" : "实际上屏：原画"
          } else {
            self.status = "实际上屏：\(backendLabel)"
          }
        }
      }
    #endif
    command.addCompletedHandler { [weak self] command in
      withExtendedLifetime((pb, y, uv, bgraCVTex, activeLease)) {}
      DispatchQueue.main.async {
        guard let self else { return }
        self.outstanding -= 1
        guard self.epoch == token else { return }
        guard command.status == .completed else {
          self.useSystemOriginal("Metal 渲染失败", requested: requested)
          return
        }
        #if targetEnvironment(simulator)
          let fallbackSuffix: String
          if requested && presentedBackendId == nil {
            fallbackSuffix =
              fallbackDetail.map { "（已请求回退原画：\($0)）" } ?? "（已请求回退原画）"
          } else {
            fallbackSuffix = ""
          }
          self.status = "模拟器渲染：\(backendLabel)\(fallbackSuffix)；系统不提供上屏确认"
        #endif
      }
    }
    command.present(drawable)
    command.commit()
  }
  private func useSystemOriginal(_ reason: String, requested: Bool) {
    invalidate()
    view.isHidden = true
    let fallbackHint = requested ? "；已请求回退原画" : ""
    status = "系统原画播放：\(reason)\(fallbackHint)；无上屏确认"
  }
}
