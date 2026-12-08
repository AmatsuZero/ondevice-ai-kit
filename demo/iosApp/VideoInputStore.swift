import Foundation

/// Reuses the existing private-copy store for Video SR inputs passed to the KMP SDK.
@MainActor
final class VideoInputStore {
    private let files: SpeechInputStore
    init(directory: URL = FileManager.default.temporaryDirectory
        .appendingPathComponent("odai-video-input-" + UUID().uuidString, isDirectory: true)) throws {
        files = try SpeechInputStore(directory: directory)
    }
    func importVideo(from source: URL) throws -> String { try files.importAudio(from: source) }
    func path(for reference: String) -> String? { files.path(for: reference) }
    func remove(reference: String) { files.remove(reference: reference) }
    func close() { files.close() }
}
