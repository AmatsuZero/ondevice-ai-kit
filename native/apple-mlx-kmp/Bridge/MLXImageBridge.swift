//
// Copyright (c) 2026 AmatsuZero. All rights reserved.
// SPDX-License-Identifier: Apache-2.0
//

import Foundation
import Metal
import ODAIKitAppleMLXVLM
import ODAIKitCore
import ODAIKitModelStore
import ODAIKitMultimodal

public typealias ODAIMLXUpdateFn = @convention(c) (
  UnsafeMutableRawPointer?, Int32, UnsafePointer<CChar>?
) -> Void

public typealias ODAIMLXDoneFn = @convention(c) (
  UnsafeMutableRawPointer?, Int32, UnsafePointer<CChar>?,
  UnsafePointer<CChar>?, UnsafePointer<CChar>?, UnsafePointer<CChar>?
) -> Void

private enum BridgeStatus: Int32 {
  case ok = 0
  case missingAssets = 1
  case unsupportedDevice = 2
  case failure = 3
  case cancelled = 4
  case invalidInput = 5
  case closed = 6
}

private enum BridgeError: Error {
  case missingAssets
  case unsupportedDevice
  case failure
  case cancelled
  case invalidInput
  case closed

  var status: BridgeStatus {
    switch self {
    case .missingAssets: return .missingAssets
    case .unsupportedDevice: return .unsupportedDevice
    case .failure: return .failure
    case .cancelled: return .cancelled
    case .invalidInput: return .invalidInput
    case .closed: return .closed
    }
  }
}

private struct GenerationResult: Sendable {
  let text: String
  let modelId: String
  let modelRevision: String
  let runtimeRevision: String
}

private enum MediaKind: Equatable {
  case image
  case video
}

private struct GenerationInput: Sendable {
  let kind: MediaKind
  let path: String?
  let prompt: String?
  let maxTokens: Int32
}

private enum Request: Sendable {
  case availability
  case generate(GenerationInput)
  case close
  case invalid
}

private func withScrubbedCString<R>(_ value: String?, _ body: (UnsafePointer<CChar>?) -> R) -> R {
  guard let value else { return body(nil) }
  return value.replacingOccurrences(of: "\0", with: "").withCString { body($0) }
}

private final class Callbacks: @unchecked Sendable {
  private let lock = NSLock()
  private let contextBits: UInt
  private let updateFn: ODAIMLXUpdateFn?
  private let doneFn: ODAIMLXDoneFn?
  private var terminalSent = false
  private var invalidSequence = false

  init(contextBits: UInt, update: ODAIMLXUpdateFn?, done: ODAIMLXDoneFn?) {
    self.contextBits = contextBits
    self.updateFn = update
    self.doneFn = done
  }

  private var contextPointer: UnsafeMutableRawPointer? {
    UnsafeMutableRawPointer(bitPattern: contextBits)
  }

  func sendUpdate(_ update: MultimodalTextUpdate) {
    guard let updateFn else { return }
    guard let sequence = Int32(exactly: update.sequence) else {
      lock.lock()
      invalidSequence = true
      lock.unlock()
      return
    }
    lock.lock()
    let blocked = terminalSent || invalidSequence
    lock.unlock()
    guard !blocked else { return }
    withScrubbedCString(update.text) { updateFn(contextPointer, sequence, $0) }
  }

  var hasInvalidSequence: Bool {
    lock.lock()
    defer { lock.unlock() }
    return invalidSequence
  }

  func emitDone(_ status: BridgeStatus,
                text: String? = nil,
                modelId: String? = nil,
                modelRevision: String? = nil,
                runtimeRevision: String? = nil) {
    guard let doneFn else { return }
    lock.lock()
    guard !terminalSent else { lock.unlock(); return }
    terminalSent = true
    lock.unlock()
    withScrubbedCString(text) { cText in
      withScrubbedCString(modelId) { cModelId in
        withScrubbedCString(modelRevision) { cModelRevision in
          withScrubbedCString(runtimeRevision) { cRuntimeRevision in
            doneFn(contextPointer, status.rawValue, cText, cModelId,
                   cModelRevision, cRuntimeRevision)
          }
        }
      }
    }
  }
}

private final class CancellationGate: @unchecked Sendable {
  private let lock = NSLock()
  private var cancelled = false

  var isCancelled: Bool {
    lock.lock()
    defer { lock.unlock() }
    return cancelled
  }

  func cancel() {
    lock.lock()
    cancelled = true
    lock.unlock()
  }
}

private final class OperationHandle: @unchecked Sendable {
  private let gate: CancellationGate
  private let task: Task<Void, Never>

  init(gate: CancellationGate, task: Task<Void, Never>) {
    self.gate = gate
    self.task = task
  }

  func requestCancel() {
    gate.cancel()
    task.cancel()
  }
}

private final class RuntimeDescriptor: @unchecked Sendable {
  let sourcePath: String
  let coordinator: SessionCoordinator

  init(sourcePath: String) {
    self.sourcePath = sourcePath
    self.coordinator = SessionCoordinator()
  }

  static var isSupportedDevice: Bool {
    #if os(iOS) && arch(arm64) && !targetEnvironment(simulator)
    guard #available(iOS 18.0, *) else { return false }
    return MTLCreateSystemDefaultDevice() != nil
    #else
    return false
    #endif
  }
}

private actor SharedModelStore {
  static let shared = SharedModelStore()

  private var store: ModelStore?

  func acquire(source: String) async throws -> ModelLease {
    guard RuntimeDescriptor.isSupportedDevice else { throw BridgeError.unsupportedDevice }
    do {
      let fm = FileManager.default
      guard let support = fm.urls(for: .applicationSupportDirectory, in: .userDomainMask).first else {
        throw BridgeError.missingAssets
      }
      let os = ProcessInfo.processInfo.operatingSystemVersion
      let compatibility = ModelCompatibility(
        backendId: SmolVLM2Model.backendId,
        backendVersion: "1.0.0",
        osVersion: "\(os.majorVersion).\(os.minorVersion).\(os.patchVersion)",
        architecture: "arm64"
      )
      let root = support.appendingPathComponent("OnDeviceAIKit/SmolVLM2", isDirectory: true)
      let store: ModelStore
      if let existing = self.store {
        store = existing
      } else {
        store = try ModelStore(root: root, compatibility: compatibility)
        self.store = store
      }
      let manifest = try SmolVLM2Model.manifest()
      switch await store.status(manifest.ref) {
      case .absent:
        try await store.install(manifest: manifest, source: URL(fileURLWithPath: source))
      case .installed:
        break
      case .installing, .invalid:
        throw BridgeError.missingAssets
      }
      return try await store.acquire(manifest.ref)
    } catch let error as BridgeError {
      throw error
    } catch {
      throw BridgeError.missingAssets
    }
  }
}

private actor SessionCoordinator {
  private var backend: MLXVLMBackend?
  private var closed = false

  func prepare(source: String, gate: CancellationGate) async throws -> MLXVLMBackend {
    guard !closed else { throw BridgeError.closed }
    try checkCancellation(gate: gate)
    if let backend { return backend }
    guard RuntimeDescriptor.isSupportedDevice else { throw BridgeError.unsupportedDevice }

    let lease = try await SharedModelStore.shared.acquire(source: source)
    let backend: MLXVLMBackend
    do {
      try checkCancellation(gate: gate)
      backend = try MLXVLMBackend(lease: lease)
    } catch {
      await lease.close()
      throw error
    }
    do {
      let availability = await backend.availability()
      try checkCancellation(gate: gate)
      if availability.reason == .closed { throw BridgeError.closed }
      guard availability.status == .available else { throw BridgeError.unsupportedDevice }
      guard !closed else { throw BridgeError.closed }
      self.backend = backend
      return backend
    } catch {
      await backend.close()
      throw error
    }
  }

  func close() async {
    guard !closed else { return }
    closed = true
    guard let backend else { return }
    self.backend = nil
    await backend.close()
  }
}

private func checkCancellation(gate: CancellationGate) throws {
  if gate.isCancelled || Task.isCancelled { throw BridgeError.cancelled }
}

private func finishGeneration(
  text: String,
  modelId: String,
  modelRevision: String,
  runtimeRevision: String,
  callbacks: Callbacks,
  gate: CancellationGate
) throws -> GenerationResult {
  try checkCancellation(gate: gate)
  guard !callbacks.hasInvalidSequence else { throw BridgeError.failure }
  guard !text.isEmpty else { throw BridgeError.failure }
  return GenerationResult(
    text: text,
    modelId: modelId,
    modelRevision: modelRevision,
    runtimeRevision: runtimeRevision
  )
}

private func runOperation(
  runtime: RuntimeDescriptor,
  request: Request,
  callbacks: Callbacks,
  gate: CancellationGate
) async {
  let result: Result<GenerationResult?, BridgeError>
  do {
    switch request {
    case .availability:
      try checkCancellation(gate: gate)
      _ = try await runtime.coordinator.prepare(source: runtime.sourcePath, gate: gate)
      try checkCancellation(gate: gate)
      result = .success(nil)
    case .generate(let input):
      try checkCancellation(gate: gate)
      guard let path = input.path, let prompt = input.prompt,
            (1...512).contains(input.maxTokens) else {
        throw BridgeError.invalidInput
      }
      if input.kind == .video && !path.hasPrefix("/") {
        throw BridgeError.invalidInput
      }
      let backend = try await runtime.coordinator.prepare(source: runtime.sourcePath, gate: gate)
      try checkCancellation(gate: gate)
      switch input.kind {
      case .image:
        let multimodalRequest: MultimodalRequest
        do {
          multimodalRequest = try MultimodalRequest(
            imageFile: URL(fileURLWithPath: path),
            prompt: prompt,
            maxOutputTokens: Int(input.maxTokens)
          )
        } catch {
          throw BridgeError.invalidInput
        }
        let output = try await backend.generate(multimodalRequest) { update in
          callbacks.sendUpdate(update)
        }
        result = .success(try finishGeneration(
          text: output.text,
          modelId: output.model.modelId,
          modelRevision: output.model.modelRevision,
          runtimeRevision: output.model.runtimeRevision,
          callbacks: callbacks,
          gate: gate
        ))
      case .video:
        let multimodalRequest: MultimodalVideoRequest
        do {
          multimodalRequest = try MultimodalVideoRequest(
            videoFile: URL(fileURLWithPath: path),
            prompt: prompt,
            maxOutputTokens: Int(input.maxTokens)
          )
        } catch {
          throw BridgeError.invalidInput
        }
        let output = try await backend.generateVideo(multimodalRequest) { update in
          callbacks.sendUpdate(update)
        }
        result = .success(try finishGeneration(
          text: output.text,
          modelId: output.model.modelId,
          modelRevision: output.model.modelRevision,
          runtimeRevision: output.model.runtimeRevision,
          callbacks: callbacks,
          gate: gate
        ))
      }
    case .close:
      await runtime.coordinator.close()
      try checkCancellation(gate: gate)
      result = .success(nil)
    case .invalid:
      throw BridgeError.invalidInput
    }
  } catch MLXVLMBackendError.invalidImage {
    result = .failure(.invalidInput)
  } catch MultimodalClientError.invalidInput(_) {
    result = .failure(.invalidInput)
  } catch let error as BridgeError {
    result = .failure(error)
  } catch is CancellationError {
    result = .failure(.cancelled)
  } catch {
    result = .failure(.failure)
  }

  if gate.isCancelled || Task.isCancelled {
    callbacks.emitDone(.cancelled)
    return
  }
  switch result {
  case .success(let value?):
    callbacks.emitDone(.ok, text: value.text, modelId: value.modelId,
                       modelRevision: value.modelRevision,
                       runtimeRevision: value.runtimeRevision)
  case .success(nil):
    callbacks.emitDone(.ok)
  case .failure(let error):
    callbacks.emitDone(error.status)
  }
}

@_cdecl("odai_mlx_runtime_create_v1")
public func odai_mlx_runtime_create_v1(_ model_source: UnsafePointer<CChar>?) -> UnsafeMutableRawPointer? {
  guard let model_source else { return nil }
  let descriptor = RuntimeDescriptor(sourcePath: String(cString: model_source))
  return Unmanaged.passRetained(descriptor).toOpaque()
}

@_cdecl("odai_mlx_runtime_release_v1")
public func odai_mlx_runtime_release_v1(_ runtime: UnsafeMutableRawPointer?) {
  guard let runtime else { return }
  _ = Unmanaged<RuntimeDescriptor>.fromOpaque(runtime).takeRetainedValue()
}

private func startRequest(
  runtime: UnsafeMutableRawPointer?,
  request: Request,
  ctx: UnsafeMutableRawPointer?,
  update: ODAIMLXUpdateFn?,
  done: ODAIMLXDoneFn?
) -> UnsafeMutableRawPointer? {
  guard let runtime, let done else { return nil }
  let descriptor = Unmanaged<RuntimeDescriptor>.fromOpaque(runtime).takeUnretainedValue()
  let callbacks = Callbacks(contextBits: UInt(bitPattern: ctx), update: update, done: done)
  let gate = CancellationGate()
  let task = Task.detached(priority: .userInitiated) {
    await runOperation(runtime: descriptor, request: request,
                       callbacks: callbacks, gate: gate)
  }
  let handle = OperationHandle(gate: gate, task: task)
  return Unmanaged.passRetained(handle).toOpaque()
}

@_cdecl("odai_mlx_operation_start_v1")
public func odai_mlx_operation_start_v1(
  _ runtime: UnsafeMutableRawPointer?,
  _ operation: Int32,
  _ image: UnsafePointer<CChar>?,
  _ prompt: UnsafePointer<CChar>?,
  _ maxTokens: Int32,
  _ ctx: UnsafeMutableRawPointer?,
  _ update: ODAIMLXUpdateFn?,
  _ done: ODAIMLXDoneFn?
) -> UnsafeMutableRawPointer? {
  guard runtime != nil, done != nil else { return nil }
  let request: Request
  switch operation {
  case 0:
    request = .availability
  case 1:
    request = .generate(GenerationInput(
      kind: .image,
      path: image.map { String(cString: $0) },
      prompt: prompt.map { String(cString: $0) },
      maxTokens: maxTokens
    ))
  case 2:
    request = .close
  default:
    request = .invalid
  }
  return startRequest(runtime: runtime, request: request, ctx: ctx,
                      update: update, done: done)
}

@_cdecl("odai_mlx_video_start_v1")
public func odai_mlx_video_start_v1(
  _ runtime: UnsafeMutableRawPointer?,
  _ video: UnsafePointer<CChar>?,
  _ prompt: UnsafePointer<CChar>?,
  _ maxTokens: Int32,
  _ ctx: UnsafeMutableRawPointer?,
  _ update: ODAIMLXUpdateFn?,
  _ done: ODAIMLXDoneFn?
) -> UnsafeMutableRawPointer? {
  guard runtime != nil, let video, let prompt, done != nil else { return nil }
  let request = Request.generate(GenerationInput(
    kind: .video,
    path: String(cString: video),
    prompt: String(cString: prompt),
    maxTokens: maxTokens
  ))
  return startRequest(runtime: runtime, request: request, ctx: ctx,
                      update: update, done: done)
}

@_cdecl("odai_mlx_operation_cancel_v1")
public func odai_mlx_operation_cancel_v1(_ operation: UnsafeMutableRawPointer?) {
  guard let operation else { return }
  Unmanaged<OperationHandle>.fromOpaque(operation).takeUnretainedValue().requestCancel()
}

@_cdecl("odai_mlx_operation_release_v1")
public func odai_mlx_operation_release_v1(_ operation: UnsafeMutableRawPointer?) {
  guard let operation else { return }
  _ = Unmanaged<OperationHandle>.fromOpaque(operation).takeRetainedValue()
}
