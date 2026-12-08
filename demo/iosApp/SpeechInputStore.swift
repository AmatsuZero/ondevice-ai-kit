import Foundation
import Darwin

/// Owns only private copies; selected references and native operation leases are independent.
@MainActor
final class SpeechInputStore {
    private struct Entry {
        let url: URL
        var selected = true
        var leases = 0
    }
    private let directory: URL
    private var entries: [String: Entry] = [:]
    private var closed = false

    /// The directory must be fresh: another store's files are never adopted or removed.
    init(directory: URL = FileManager.default.temporaryDirectory
        .appendingPathComponent("odai-speech-" + UUID().uuidString, isDirectory: true)) throws {
        self.directory = directory
        try FileManager.default.createDirectory(at: directory.deletingLastPathComponent(),
                                                withIntermediateDirectories: true)
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: false)
    }

    func importAudio(from source: URL) throws -> String {
        guard !closed, source.isFileURL else { throw InputError.invalidReference }
        let scoped = source.startAccessingSecurityScopedResource()
        defer { if scoped { source.stopAccessingSecurityScopedResource() } }
        let values = try source.resourceValues(forKeys: [.isRegularFileKey])
        guard values.isRegularFile == true else { throw InputError.invalidReference }
        let token = UUID().uuidString.lowercased()
        let copy = directory.appendingPathComponent(token).appendingPathExtension(source.pathExtension)
        do {
            try FileManager.default.copyItem(at: source, to: copy)
        } catch {
            try? FileManager.default.removeItem(at: copy)
            throw error
        }
        entries[token] = Entry(url: copy)
        return token
    }

    func path(for reference: String) -> String? {
        guard !closed, let entry = entries[reference], entry.selected else { return nil }
        return entry.url.path
    }

    func remove(reference: String) {
        guard entries[reference] != nil else { return }
        entries[reference]?.selected = false
        collect(reference)
    }

    func close() {
        closed = true
        for reference in Array(entries.keys) { remove(reference: reference) }
        removeEmptyDirectory()
    }

    private func collect(_ reference: String) {
        guard let entry = entries[reference], !entry.selected, entry.leases == 0 else { return }
        // Retain failed deletions for a subsequent close() retry.
        do { try FileManager.default.removeItem(at: entry.url); entries.removeValue(forKey: reference) }
        catch { return }
        removeEmptyDirectory()
    }

    private func removeEmptyDirectory() {
        if closed && entries.isEmpty {
            // Atomic, nonrecursive removal: never delete a file this store does not own.
            directory.withUnsafeFileSystemRepresentation { path in
                if let path { _ = rmdir(path) }
            }
        }
    }

    private enum InputError: Error { case invalidReference }
}
