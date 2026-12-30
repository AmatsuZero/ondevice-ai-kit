//
// Copyright (c) 2026 AmatsuZero. All rights reserved.
// SPDX-License-Identifier: Apache-2.0
//

import Foundation
import ODAIKitDemo

/// Hosts the CMP multimodal input lifecycle and delegates capability behavior to the KMP SDK.
@MainActor
final class MultimodalHost: NSObject, @preconcurrency MultimodalVideoDemoActions {
  var supportsVideoInput: Bool { videoStore != nil && videoPicker != nil }
  var isPresentingPicker: Bool {
    pendingPicker != nil ||
      imagePickerController?.isPresenting == true ||
      videoPickerController?.isPresenting == true
  }
  private let store: MultimodalInputStore
  private let videoStore: MultimodalInputStore?
  private let videoPicker: ((@escaping (URL?) -> Void) throws -> Void)?
  private let imageBackend: IosMultimodalImageBackend?
  private let backendProvider: MultimodalBackendProvider?
  private let picker: (@escaping (URL?) -> Void) throws -> Void
  private let imagePickerController: MultimodalFilePicker?
  private let videoPickerController: MultimodalFilePicker?
  private var selectedStore: MultimodalInputStore
  private var storeByRef: [String: MultimodalInputStore] = [:]
  private var selected: String?
  private var pickerGeneration = 0
  private var pendingPicker: Int?
  private var foreground = true
  private var closed = false
  private let importInput: @MainActor (MultimodalInputStore, URL) throws -> Task<String, Error>
  private var importGeneration = 0
  private var importOperation: Task<String, Error>?
  private var preserveImportOnNextBackground = false
  private(set) var inputTask: Task<Void, Never>?

  private(set) lazy var model: MultimodalViewModel = {
    let viewModel = MainViewControllerKt.createIosMultimodalViewModel(
      resolveInputPath: { [weak self] reference in
        guard let self else { return nil }
        return (self.storeByRef[reference] ?? self.selectedStore).path(for: reference)
      },
      supportsVideo: self.supportsVideoInput,
      onInputAcquired: { [weak self] reference in
        guard let self else { return }
        let owner = self.storeByRef[reference] ?? self.selectedStore
        _ = owner.retain(reference: reference)
      },
      onInputReleased: { [weak self] reference in
        guard let self else { return }
        let owner = self.storeByRef[reference] ?? self.selectedStore
        if owner.release(reference: reference) && reference != self.selected {
          self.storeByRef.removeValue(forKey: reference)
        }
      },
      imageBackend: self.imageBackend,
      backendProvider: self.backendProvider
    )
    if self.imageBackend != nil || self.backendProvider != nil {
      viewModel.updateTokenBudget(budget: "64")
    }
    return viewModel
  }()

  init(
    store: MultimodalInputStore,
    videoStore: MultimodalInputStore? = nil,
    videoPicker: ((@escaping (URL?) -> Void) throws -> Void)? = nil,
    imagePickerController: MultimodalFilePicker? = nil,
    videoPickerController: MultimodalFilePicker? = nil,
    importInput: @escaping @MainActor (MultimodalInputStore, URL) throws -> Task<String, Error> = {
      try $0.startImport(from: $1)
    },
    imageBackend: IosMultimodalImageBackend? = nil,
    backendProvider: MultimodalBackendProvider? = nil,
    picker: @escaping (@escaping (URL?) -> Void) throws -> Void
  ) {
    self.store = store
    self.selectedStore = store
    self.videoStore = videoStore
    self.videoPicker = videoPicker
    self.imagePickerController = imagePickerController
    self.videoPickerController = videoPickerController
    self.picker = picker
    self.importInput = importInput
    self.imageBackend = imageBackend
    self.backendProvider = backendProvider
    super.init()
  }

  static func make() throws -> MultimodalHost {
    let picker = MultimodalFilePicker()
    #if ODAI_MLX_IMAGE_DEMO
    let imageBackend: IosMultimodalImageBackend? = IosMultimodalImageBackend(runtime: SmolVLMImageRuntime())
    #else
    let imageBackend: IosMultimodalImageBackend? = nil
    #endif
    return try MultimodalHost(
      store: MultimodalInputStore(),
      imagePickerController: picker,
      imageBackend: imageBackend,
      backendProvider: try makeSdkBackend(),
      picker: { picker.present(reply: $0) }
    )
  }

  static func makeVideo() throws -> MultimodalHost {
    let picker = MultimodalFilePicker()
    let inputs = try MultimodalInputStore()
    return MultimodalHost(
      store: inputs,
      videoStore: inputs,
      videoPicker: { picker.presentVideo(reply: $0) },
      imagePickerController: picker,
      videoPickerController: picker,
      backendProvider: try makeSdkBackend(),
      picker: { picker.present(reply: $0) }
    )
  }

  private static func makeSdkBackend() throws -> MultimodalBackendProvider? {
    #if ODAI_KMP_MLX_DEMO
    let documents = try FileManager.default.url(
      for: .documentDirectory, in: .userDomainMask, appropriateFor: nil, create: true
    )
    let model = documents.appendingPathComponent("smolvlm2-model", isDirectory: true)
    return MlxMultimodalBackend.shared.create(modelSourceDirectory: model.path)
    #else
    return nil
    #endif
  }

  func selectImageFile() { selectInput(video: false) }
  func selectVideoFile() { selectInput(video: true) }

  private func selectInput(video: Bool) {
    guard !closed, foreground, model.state.controlsEnabled else { return }
    if video, !supportsVideoInput {
      model.inputFailed()
      return
    }
    cancelImport()
    pendingPicker = nil
    guard let target = video ? videoStore : store,
      let picker = video ? videoPicker : picker
    else {
      model.inputFailed()
      return
    }
    pickerGeneration += 1
    let ticket = pickerGeneration
    pendingPicker = ticket
    do {
      try picker { [weak self] source in
        guard let self, !self.closed, !self.model.state.closed, self.pendingPicker == ticket else {
          return
        }
        self.pendingPicker = nil
        guard let source else { return }
        self.preserveImportOnNextBackground = true
        self.beginImport(from: source, into: target, video: video)
      }
    } catch {
      if pendingPicker == ticket {
        pendingPicker = nil
        model.inputFailed()
      }
    }
  }

  private func beginImport(from source: URL, into target: MultimodalInputStore, video: Bool) {
    let ticket = importGeneration
    do {
      let operation = try importInput(target, source)
      importOperation = operation
      inputTask = Task { [weak self] in
        do {
          let token = try await operation.value
          guard let self, !self.closed, !self.model.state.closed,
            self.importGeneration == ticket, !operation.isCancelled
          else {
            self?.preserveImportOnNextBackground = false
            target.remove(reference: token)
            return
          }
          self.importOperation = nil
          self.inputTask = nil
          self.preserveImportOnNextBackground = false
          let previous = self.selected
          let previousStore = self.selectedStore
          self.storeByRef[token] = target
          self.selected = token
          self.selectedStore = target
          if video {
            self.model.selectVideo(reference: token, displayName: source.lastPathComponent)
          } else {
            self.model.selectImage(reference: token, displayName: source.lastPathComponent)
          }
          if let previous, previousStore.remove(reference: previous) {
            self.storeByRef.removeValue(forKey: previous)
          }
        } catch {
          self?.preserveImportOnNextBackground = false
          guard let self, self.importGeneration == ticket, !self.closed,
            !self.model.state.closed
          else { return }
          self.importOperation = nil
          self.inputTask = nil
          if !(error is CancellationError) { self.model.inputFailed() }
        }
      }
    } catch {
      preserveImportOnNextBackground = false
      if !(error is CancellationError) { model.inputFailed() }
    }
  }

  private func cancelImport() {
    importGeneration += 1
    preserveImportOnNextBackground = false
    importOperation?.cancel()
    importOperation = nil
    inputTask = nil
  }

  deinit { importOperation?.cancel() }

  func clearImageFile() {
    guard !closed else { return }
    pickerGeneration += 1
    pendingPicker = nil
    cancelImport()
    let kind = model.state.inputKind
    if kind == .video {
      model.selectVideo(reference: nil, displayName: nil)
    } else {
      model.selectImage(reference: nil, displayName: nil)
    }
    if let selected {
      let owner = storeByRef[selected] ?? selectedStore
      if owner.remove(reference: selected) { storeByRef.removeValue(forKey: selected) }
    }
    selected = nil
  }

  func leavePage() {
    pendingPicker = nil
    cancelImport()
    model.leavePage()
  }

  func leaveMultimodalPage() { leavePage() }

  func background(preservePicker: Bool = false) {
    let preserveImport = preservePicker || preserveImportOnNextBackground
    preserveImportOnNextBackground = false
    foreground = false
    if !preserveImport {
      pendingPicker = nil
      cancelImport()
    }
    model.background()
  }

  func onForeground() {
    guard !closed else { return }
    foreground = true
    if !model.state.refreshing && model.state.controlsEnabled { model.refreshBackends() }
  }

  func close() {
    if !closed {
      closed = true
      pendingPicker = nil
      cancelImport()
      imagePickerController?.close()
      if videoPickerController !== imagePickerController { videoPickerController?.close() }
      model.close()
      store.close()
      videoStore?.close()
      selected = nil
    } else {
      store.close()
      videoStore?.close()
    }
  }
}
