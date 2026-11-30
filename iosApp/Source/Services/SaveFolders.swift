import Foundation

/// Save folders on iOS: the default folder and the security-scoped bookmarks of custom folders.
///
/// "Save to" itself (Default / Custom, the stored choice and token, the "can't access" state) is the shared
/// Kotlin SaveDestController, as on Android and Windows. This type only does what needs Foundation:
/// making a bookmark from a picked folder, resolving it, and keeping its security scope open.
///
/// - The token Kotlin stores is the bookmark data in base64.
/// - A resolved folder keeps its scope open until `release(token:)` (the custom folder is used for the
///   app's lifetime), so receiving needs no start/stop per file.
/// - Bookmarks are resolved with `.withoutImplicitStartAccessing`: resolving otherwise opens the scope once
///   by itself, and with our own start that scope count is 2 while stop is called once (verified on iPadOS 27.2.1 /
///   24B156: CoreServicesInternal's createByResolvingBookmarkDataInternal starts access unless option 0x8000 is set).
@MainActor
final class SaveFolders {
    static let shared = SaveFolders()
    nonisolated private static let tag = "SaveFolders"

    /// Token -> folder whose security scope this process holds.
    private var open: [String: URL] = [:]

    private init() {}

    /// App display name (resolved from the Bundle at runtime), the name of the default folder.
    nonisolated static var appDisplayName: String {
        (Bundle.main.object(forInfoDictionaryKey: "CFBundleDisplayName") as? String)
            ?? (Bundle.main.object(forInfoDictionaryKey: "CFBundleName") as? String)
            ?? "App"
    }

    /// Default folder: Documents/<app display name>/ (always available; visible in Files through UIFileSharingEnabled).
    nonisolated static var defaultRoot: URL {
        let dir = FileManager.default.urls(for: .documentDirectory, in: .userDomainMask)[0]
            .appendingPathComponent(appDisplayName, isDirectory: true)
        do {
            try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        } catch {
            qlog(.error, tag, "Can't create the default save folder: \(error)")
        }
        return dir
    }

    /// Token for a folder picked in Files (nil if the bookmark can't be made).
    /// The picker's URL carries its own scope; it is opened only while the bookmark is made.
    func makeToken(_ picked: URL) -> String? {
        let accessed = picked.startAccessingSecurityScopedResource()
        defer { if accessed { picked.stopAccessingSecurityScopedResource() } }
        do {
            let token = try picked.bookmarkData().base64EncodedString()
            qlog(.info, Self.tag, "Bookmark made: \(picked.lastPathComponent)")
            return token
        } catch {
            qlog(.error, Self.tag, "Failed to create bookmark: \(picked.lastPathComponent): \(error)")
            return nil
        }
    }

    struct Resolved {
        let name: String
        /// Real path, nil without access (scope refused, or no longer a folder).
        let path: String?
        /// New token when the bookmark was stale and could be recreated.
        let refreshedToken: String?
    }

    /// Resolves a token and keeps its scope open. nil if the bookmark can't be resolved (the folder is gone).
    func resolve(token: String) -> Resolved? {
        if let url = open[token] {
            return Resolved(name: url.lastPathComponent, path: Self.directoryPath(url), refreshedToken: nil)
        }
        guard let data = Data(base64Encoded: token) else {
            qlog(.error, Self.tag, "Unreadable save folder token")
            return nil
        }
        var stale = false
        let url: URL
        do {
            url = try URL(resolvingBookmarkData: data, options: [.withoutImplicitStartAccessing],
                          relativeTo: nil, bookmarkDataIsStale: &stale)
        } catch {
            qlog(.warning, Self.tag, "Failed to resolve bookmark: \(error)")
            return nil
        }
        guard url.startAccessingSecurityScopedResource() else {
            qlog(.warning, Self.tag, "Can't get security scope: \(url.lastPathComponent)")
            return Resolved(name: url.lastPathComponent, path: nil, refreshedToken: nil)
        }
        var refreshed: String?
        if stale {
            refreshed = (try? url.bookmarkData())?.base64EncodedString()
            qlog(refreshed != nil ? .info : .warning, Self.tag,
                 refreshed != nil ? "Recreated stale bookmark" : "Couldn't recreate stale bookmark")
        }
        open[token] = url
        if let refreshed { open[refreshed] = url }
        qlog(.debug, Self.tag, "folder: \(url.path)")
        return Resolved(name: url.lastPathComponent, path: Self.directoryPath(url), refreshedToken: refreshed)
    }

    /// Closes the scope of a folder that is no longer used.
    func release(token: String) {
        guard let url = open[token] else { return }
        // A refreshed token points at the same URL: drop every alias and stop once
        open = open.filter { $0.value != url }
        url.stopAccessingSecurityScopedResource()
        qlog(.debug, Self.tag, "released: \(url.lastPathComponent)")
    }

    /// Real path (/var -> /private/var), nil if the folder no longer exists or isn't a folder.
    nonisolated private static func directoryPath(_ url: URL) -> String? {
        var isDir: ObjCBool = false
        guard FileManager.default.fileExists(atPath: url.path, isDirectory: &isDir), isDir.boolValue else {
            qlog(.warning, tag, "folder missing: \(url.lastPathComponent)")
            return nil
        }
        return realPath(url.path)
    }

    /// Real path for display and saving (resolves links like /var -> /private/var). The original path if unresolvable.
    nonisolated static func realPath(_ path: String) -> String {
        guard let p = realpath(path, nil) else { return path }
        defer { free(p) }
        return String(cString: p)
    }
}
