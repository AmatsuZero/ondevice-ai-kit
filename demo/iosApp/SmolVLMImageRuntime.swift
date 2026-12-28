//
// Copyright (c) 2026 AmatsuZero. All rights reserved.
// SPDX-License-Identifier: Apache-2.0
//

#if ODAI_MLX_IMAGE_DEMO

import Foundation
import ODAIKitAppleMLXVLM
import ODAIKitDemo
import ODAIKitModelStore
import ODAIKitMultimodal

private enum SmolVLMImageError: Error {
  case unsupportedDevice
  case missingAssets
  case closed
}

private struct UpdateReceiverBridge: @unchecked Sendable {
  let receiver: IosMultimodalUpdateReceiver
  func receive(_ update: ODAIKitDemo.MultimodalTextUpdate) {
    receiver.receive(update: update)
  }
}

private struct AvailabilityCompletionBridge: @unchecked Sendable {
  let completion: IosMultimodalAvailabilityCompletion
  func complete(reason: ODAIKitDemo.UnavailableReason?) {
    completion.complete(reason: reason)
  }
}

private struct ImageCompletionBridge: @unchecked Sendable {
  let completion: IosMultimodalImageCompletion
  func complete(payload: ODAIKitDemo.MultimodalTextPayload?,
                reason: ODAIKitDemo.UnavailableReason?,
                invalidImage: Bool) {
    completion.complete(payload: payload, reason: reason, invalidImage: invalidImage)
  }
}

private struct CloseCompletionBridge: @unchecked Sendable {
  let completion: IosMultimodalCloseCompletion
  func complete() {
    completion.complete()
  }
}

private final class SmolVLMImageCancellation: IosMultimodalCancellation {
  private let task: Task<Void, Never>
  init(task: Task<Void, Never>) { self.task = task }
  func cancel() { task.cancel() }
}

private actor SmolVLMImageCoordinator {
  private var preparation: (id: UUID, task: Task<MLXVLMBackend, Error>)?
  private var closeTask: Task<Void, Never>?
  private var closed = false

  private static var isSupportedDevice: Bool {
    #if os(iOS) && arch(arm64) && !targetEnvironment(simulator)
    true
    #else
    false
    #endif
  }

  func isClosed() -> Bool { closed }

  func availabilityReason() async -> ODAIKitDemo.UnavailableReason? {
    if closed { return .closed }
    guard Self.isSupportedDevice else { return .unsupportedDevice }
    do {
      _ = try await prepare()
      return closed ? .closed : nil
    } catch let error as SmolVLMImageError {
      switch error {
      case .unsupportedDevice: return .unsupportedDevice
      case .missingAssets: return .missingAssets
      case .closed: return .closed
      }
    } catch {
      return closed ? .closed : .missingAssets
    }
  }

  func prepare() async throws -> MLXVLMBackend {
    guard !closed else { throw SmolVLMImageError.closed }
    let active: (id: UUID, task: Task<MLXVLMBackend, Error>)
    if let preparation {
      active = preparation
    } else {
      active = (UUID(), makePrepareTask())
      preparation = active
    }
    do {
      let prepared = try await active.task.value
      guard !closed else { throw SmolVLMImageError.closed }
      return prepared
    } catch {
      if preparation?.id == active.id { preparation = nil }
      throw error
    }
  }

  private func makePrepareTask() -> Task<MLXVLMBackend, Error> {
    Task {
      do {
        guard Self.isSupportedDevice else { throw SmolVLMImageError.unsupportedDevice }
        let fm = FileManager.default
        guard let support = fm.urls(for: .applicationSupportDirectory, in: .userDomainMask).first,
              let documents = fm.urls(for: .documentDirectory, in: .userDomainMask).first else {
          throw SmolVLMImageError.missingAssets
        }
        let os = ProcessInfo.processInfo.operatingSystemVersion
        let compatibility = ModelCompatibility(
          backendId: SmolVLM2Model.backendId,
          backendVersion: "1.0.0",
          osVersion: "\(os.majorVersion).\(os.minorVersion).\(os.patchVersion)",
          architecture: "arm64"
        )
        let root = support.appendingPathComponent("smolvlm2-model-cache", isDirectory: true)
        let store = try ModelStore(root: root, compatibility: compatibility)
        let manifest = try SmolVLM2Model.manifest()
        switch await store.status(manifest.ref) {
        case .absent:
          let folder = documents.appendingPathComponent("smolvlm2-model", isDirectory: true)
          try await store.install(manifest: manifest, source: folder)
        case .installed:
          break
        case .installing, .invalid:
          throw SmolVLMImageError.missingAssets
        }
        let lease = try await store.acquire(manifest.ref)
        do {
          return try MLXVLMBackend(lease: lease)
        } catch {
          await lease.close()
          throw error
        }
      } catch let error as SmolVLMImageError {
        throw error
      } catch {
        throw SmolVLMImageError.missingAssets
      }
    }
  }

  func close() async {
    if let existing = closeTask {
      await existing.value
      return
    }
    closed = true
    let preparing = preparation?.task
    preparation = nil
    let task = Task {
      if let preparing, let prepared = try? await preparing.value {
        await prepared.close()
      }
    }
    closeTask = task
    await task.value
  }
}

final class SmolVLMImageRuntime: IosMultimodalImageRuntime, @unchecked Sendable {
  private let coordinator = SmolVLMImageCoordinator()

  init() {}

  func availability(completion: IosMultimodalAvailabilityCompletion) {
    let bridge = AvailabilityCompletionBridge(completion: completion)
    let coordinator = self.coordinator
    Task {
      let reason = await coordinator.availabilityReason()
      bridge.complete(reason: reason)
    }
  }

  func startImage(
    request: ODAIKitDemo.MultimodalImageRequest,
    updates: IosMultimodalUpdateReceiver,
    completion: IosMultimodalImageCompletion
  ) -> any IosMultimodalCancellation {
    let coordinator = self.coordinator
    let updateBridge = UpdateReceiverBridge(receiver: updates)
    let completionBridge = ImageCompletionBridge(completion: completion)
    let imagePath = request.imagePath
    let prompt = request.prompt
    let maxOutputTokens = Int(request.maxOutputTokens)
    let task = Task {
      var payload: ODAIKitDemo.MultimodalTextPayload?
      var reason: ODAIKitDemo.UnavailableReason?
      var invalidImage = false
      defer {
        completionBridge.complete(payload: payload, reason: reason, invalidImage: invalidImage)
      }
      do {
        try Task.checkCancellation()
        let backend = try await coordinator.prepare()
        try Task.checkCancellation()
        let nativeRequest = try ODAIKitMultimodal.MultimodalRequest(
          imageFile: URL(fileURLWithPath: imagePath),
          prompt: prompt,
          maxOutputTokens: maxOutputTokens
        )
        let output = try await backend.generate(nativeRequest) { update in
          updateBridge.receive(ODAIKitDemo.MultimodalTextUpdate(
            sequence: Int32(update.sequence),
            text: update.text
          ))
        }
        payload = ODAIKitDemo.MultimodalTextPayload(
          text: output.text,
          model: ODAIKitDemo.MultimodalModelIdentity(
            modelId: output.model.modelId,
            modelRevision: output.model.modelRevision,
            runtimeRevision: output.model.runtimeRevision
          )
        )
      } catch MLXVLMBackendError.invalidImage {
        invalidImage = true
      } catch let error as SmolVLMImageError {
        switch error {
        case .unsupportedDevice: reason = .unsupportedDevice
        case .missingAssets: reason = .missingAssets
        case .closed: reason = .closed
        }
      } catch is CancellationError {
        reason = await coordinator.isClosed() ? .closed : nil
      } catch {
        reason = await coordinator.isClosed() ? .closed : nil
      }
    }
    return SmolVLMImageCancellation(task: task)
  }

  func close(completion: IosMultimodalCloseCompletion) {
    let bridge = CloseCompletionBridge(completion: completion)
    let coordinator = self.coordinator
    Task {
      await coordinator.close()
      bridge.complete()
    }
  }
}

#endif
