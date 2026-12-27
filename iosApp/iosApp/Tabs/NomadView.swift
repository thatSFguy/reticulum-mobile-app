// SPDX-License-Identifier: AGPL-3.0-only
//
// Nomad tab — list nomadnetwork.node destinations, fetch
// /page/index.mu via the engine when a node is tapped, render the
// resulting micron document with the full MicronView renderer.
//
// Scope: list browsing + rich micron rendering (MicronView.swift),
// history-aware Back across same-node AND cross-node nav, per-row
// favorite toggle, per-row meta line (hops/RSSI/age), page-level
// identify toggle, per-page clear-cache, and /file/ downloads.
// In-page links are dispatched through the shared `parseLinkTarget`
// (commonMain) so same-node, cross-node `<hex>:/path`, and `lxmf@`
// links all route the same way Android's NomadScreen does.

import Shared
import SwiftUI
import UniformTypeIdentifiers

/// `@AppStorage` key for the page-search node, shared with SettingsView.
let nomadSearchNodeStorageKey = "nomad.searchNode"

struct NomadView: View {
    @EnvironmentObject private var store: ReticulumStore

    enum Filter: String, CaseIterable, Identifiable {
        case all = "All"
        case favorites = "Favorites"
        var id: String { rawValue }
    }

    /// Hashable navigation target. Used both for in-list taps (with
    /// the default `/page/index.mu` path) and for the deep-link
    /// observer that handles `OpenNomadPageEvent`. The pair is the
    /// minimum NomadPageView needs to bootstrap a fetch.
    struct NomadNavRef: Hashable {
        let hash: String
        let path: String
        /// Set for a page search, so the page opens on the results.
        var postData: [String: String]? = nil
    }

    @State private var filter: Filter = .all
    @State private var search: String = ""
    /// Stored page-search node; see `resolveNomadSearchNode`.
    @AppStorage(nomadSearchNodeStorageKey) private var storedSearchNode: String?
    /// Programmatic-nav path so the OpenNomadPageEvent deep-link can
    /// push a target without the user picking a list row. NavigationLinks
    /// now use value-based push, with `.navigationDestination` mapping
    /// a [NomadNavRef] back to the page view.
    @State private var path: NavigationPath = NavigationPath()

    var body: some View {
        NavigationStack(path: $path) {
            VStack(spacing: 0) {
                filterBar
                searchField
                pageSearchRow
                List(filtered, id: \.id) { node in
                    NavigationLink(value: NomadNavRef(hash: node.hash, path: "/page/index.mu")) {
                        NomadRow(
                            node: node,
                            onToggleFavorite: { fav in
                                store.toggleFavorite(hash: node.hash, favorite: fav)
                            }
                        )
                    }
                }
                .listStyle(.plain)
                .scrollDismissesKeyboard(.immediately)
                .overlay {
                    if filtered.isEmpty {
                        ContentUnavailableView(
                            "No NomadNet nodes",
                            systemImage: "doc.text.magnifyingglass",
                            description: Text(emptyMessage)
                        )
                    }
                }
            }
            .navigationTitle("Nomad")
            .navigationDestination(for: NomadNavRef.self) { ref in
                if let node = store.allDestinations.first(where: { ($0.hash as String) == ref.hash }) {
                    NomadPageView(node: node, initialPath: ref.path, initialPostData: ref.postData)
                } else {
                    ContentUnavailableView(
                        "Destination not found",
                        systemImage: "questionmark.circle",
                        description: Text("This destination is no longer in the local store. Re-add it by hash to retry.")
                    )
                }
            }
        }
        // Open-Nomad-page deep-link (e.g. a `<destHash>:/path` link
        // tapped in an LXMF message bubble). ContentView already
        // switched the tab; we reset the existing nav stack and push
        // the requested destination + path so the user lands directly
        // on the fetched page.
        .onChange(of: store.openNomadPageEvent) { _, new in
            guard let event = new else { return }
            if !path.isEmpty { path.removeLast(path.count) }
            path.append(NomadNavRef(hash: event.hash, path: event.path))
        }
    }

    private var filterBar: some View {
        ScrollView(.horizontal, showsIndicators: false) {
            HStack {
                ForEach(Filter.allCases) { f in
                    let selected = filter == f
                    Button { filter = f } label: { Text(f.rawValue) }
                        .buttonStyle(.bordered)
                        .tint(selected ? Color.accentColor : Color.secondary)
                }
            }
            .padding(.horizontal)
            .padding(.top, 8)
        }
    }

    private var searchField: some View {
        HStack {
            Image(systemName: "magnifyingglass").foregroundStyle(.secondary)
            TextField("Search by name or hash", text: $search)
                .textInputAutocapitalization(.never)
                .autocorrectionDisabled()
            if !search.isEmpty {
                Button { search = "" } label: { Image(systemName: "xmark.circle.fill") }
                    .buttonStyle(.plain)
                    .foregroundStyle(.secondary)
            }
        }
        .padding(8)
        .background(Color.secondary.opacity(0.08))
        .clipShape(RoundedRectangle(cornerRadius: 8))
        .padding(.horizontal)
        .padding(.vertical, 6)
    }

    private var searchNodeHash: String? {
        NomadSearchNodeKt.resolveNomadSearchNode(stored: storedSearchNode)
    }

    private var trimmedSearch: String {
        search.trimmingCharacters(in: .whitespacesAndNewlines)
    }

    @ViewBuilder
    private var pageSearchRow: some View {
        if let hash = searchNodeHash, !trimmedSearch.isEmpty {
            Button { runPageSearch() } label: {
                HStack(spacing: 12) {
                    Image(systemName: "magnifyingglass").foregroundStyle(Color.accentColor)
                    VStack(alignment: .leading, spacing: 2) {
                        Text("Search pages for “\(trimmedSearch)”").lineLimit(1)
                        Text("Sent to \(searchNodeName(hash: hash))")
                            .font(.caption)
                            .foregroundStyle(.secondary)
                            .lineLimit(1)
                    }
                    Spacer()
                }
                .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .padding(.horizontal)
            .padding(.bottom, 6)
        }
    }

    private func searchNodeName(hash: String) -> String {
        let name = store.allDestinations.first { ($0.hash as String) == hash }?.effectiveDisplayName ?? ""
        return name.isEmpty ? String(hash.prefix(8)) + "…" : name
    }

    /// Only ever called from a tap on the row that names the node. The
    /// box filters the list on every keystroke, so neither typing nor
    /// the keyboard's return key may send anything off the device. The page view starts with
    /// identify off, so the node gets the query and not who asked
    /// (SPEC §11.6.6).
    private func runPageSearch() {
        guard let hash = searchNodeHash, !trimmedSearch.isEmpty else { return }
        if !store.allDestinations.contains(where: { ($0.hash as String) == hash }) {
            store.addLinkedDestination(hashHex: hash, nameHint: "")
            store.requestPath(hashHex: hash)
        }
        path.append(NomadNavRef(
            hash: hash,
            path: NomadSearchNodeKt.NOMAD_SEARCH_PATH,
            postData: NomadSearchNodeKt.nomadSearchPostData(query: trimmedSearch)
        ))
    }

    private var filtered: [StoredDestination] {
        let nomadNodes = store.allDestinations.filter { $0.appName == "nomadnetwork.node" }
        let byFilter: [StoredDestination] = {
            switch filter {
            case .all: return nomadNodes
            case .favorites: return nomadNodes.filter { $0.favorite }
            }
        }()
        let q = search.trimmingCharacters(in: .whitespaces).lowercased()
        guard !q.isEmpty else { return byFilter }
        return byFilter.filter { d in
            d.effectiveDisplayName.lowercased().contains(q) ||
                d.displayName.lowercased().contains(q) ||
                (d.appLabel?.lowercased().contains(q) ?? false) ||
                d.hash.lowercased().contains(q)
        }
    }

    private var emptyMessage: String {
        if !search.isEmpty { return "Nothing matches “\(search)”." }
        switch filter {
        case .all: return "Connect a transport on Settings; nodes appear here as their announces arrive."
        case .favorites: return "Star a NomadNet node from this tab to bring it here."
        }
    }
}

// MARK: - Row

private struct NomadRow: View {
    let node: StoredDestination
    let onToggleFavorite: (Bool) -> Void

    var body: some View {
        HStack(spacing: 8) {
            VStack(alignment: .leading, spacing: 2) {
                Text(displayName)
                    .font(.body)
                Text(node.hash)
                    .font(.caption.monospaced())
                    .foregroundStyle(.secondary)
                    .lineLimit(1)
                    .truncationMode(.middle)
                if !meta.isEmpty {
                    Text(meta)
                        .font(.caption2)
                        .foregroundStyle(.secondary)
                }
            }
            Spacer()
            // NavigationLink swallows tap on the whole row; wrap the
            // star in a Button with .buttonStyle(.borderless) so iOS
            // routes the tap to the button only, not the row.
            Button { onToggleFavorite(!node.favorite) } label: {
                Image(systemName: node.favorite ? "star.fill" : "star")
                    .foregroundStyle(node.favorite ? Color.accentColor : .secondary)
            }
            .buttonStyle(.borderless)
        }
    }

    private var displayName: String {
        let name = node.effectiveDisplayName
        if !name.isEmpty { return name }
        return node.appLabel ?? "(unnamed)"
    }

    /// `<hops> hop(s) · RSSI <X> dBm · seen Xm ago`.
    /// Mirrors the same shape NodesView.NodeRow uses. The predictive
    /// "stale" / "far — link may be slow" flags (and their red/orange
    /// tint) were dropped for parity with Android: per-network announce
    /// cadences made the staleness guess misleading, so the line is
    /// facts-only in a neutral colour.
    private var meta: String {
        let now = Int64(Date().timeIntervalSince1970 * 1000)
        let ageMs = max(0, now - node.lastSeen)
        var parts: [String] = []
        if node.hopCount > 0 { parts.append("\(node.hopCount) hop\(node.hopCount == 1 ? "" : "s")") }
        if let r = node.rssi { parts.append("RSSI \(Int(truncating: r)) dBm") }
        if node.lastSeen > 0 { parts.append("seen \(formatAge(ageMs))") }
        return parts.joined(separator: " · ")
    }

    private func formatAge(_ ageMs: Int64) -> String {
        let s = ageMs / 1000
        if s < 60 { return "\(s)s ago" }
        if s < 3600 { return "\(s / 60)m ago" }
        if s < 86_400 { return "\(s / 3600)h ago" }
        return "\(s / 86_400)d ago"
    }
}

// MARK: - Per-page fetch + render

/// One entry on the Nomad page-history stack — carries enough to
/// restore a cross-node hop AND replay the form submit that
/// produced the page. `postData == nil` means "the page was a
/// plain GET, re-fetch as such on Back"; non-nil means "POST these
/// `field_<name>` / `var_<k>` entries on Back so a search-results
/// page comes back with its query, not an empty form".
private struct NomadHistoryEntry {
    let hash: String
    let title: String
    let path: String
    let postData: [String: String]?
}

private struct NomadPageView: View {
    /// The node this view was opened on — kept only to seed the
    /// initial `currentHash` / `currentTitle` and as a favorite
    /// fallback. Cross-node link follow swaps `currentHash` away
    /// from it.
    let node: StoredDestination
    @EnvironmentObject private var store: ReticulumStore
    /// Standard SwiftUI pop-the-NavigationStack handle — used by the
    /// smart leading-edge Back button as the fallback when the
    /// in-page history stack is empty.
    @Environment(\.dismiss) private var dismiss

    /// Destination + title currently being browsed. Starts as `node`
    /// and is reassigned in place when a cross-node link is followed
    /// (mirrors the Android `selected` @State on NomadScreen).
    @State private var currentHash: String
    @State private var currentTitle: String

    @State private var pageState: PageState = .loading
    @State private var hasStartedFirstLoad = false
    @State private var path: String = "/page/index.mu"
    /// Stack of previously-visited (node, path, postData?) entries.
    /// Each in-page link follow pushes the current location before
    /// navigating; the leading-edge Back button pops it. Covers
    /// same-node AND cross-node nav, and replays the form POST that
    /// produced the page so a back-from-result lands on the full
    /// search results, not the empty form.
    @State private var history: [NomadHistoryEntry] = []
    /// Forward stack — the mirror of `history`, per upstream's ctrl-F
    /// (`Browser.py:26-27`). Back moves an entry here, Forward moves it
    /// out, and any new navigation drops it so Forward can never
    /// resurrect a branch the user left.
    @State private var forward: [NomadHistoryEntry] = []
    /// "Go to page" (upstream ctrl-U, `Browser.py:1135-1164`).
    @State private var showUrlDialog: Bool = false
    @State private var urlDraft: String = ""
    @State private var urlError: String? = nil
    /// The POST data (if any) that produced the currently-displayed
    /// page. `nil` when the page was a plain GET. Captured into the
    /// next pushed `NomadHistoryEntry` so Back can replay the submit.
    @State private var currentPagePostData: [String: String]? = nil
    /// Opt-in LINKIDENTIFY before REQUEST. Required for ALLOW_LIST
    /// pages whose handler keys auth on the remote identity hash.
    /// Off by default — identifying reveals the user's long-term
    /// identity hash to the page operator (SPEC.md §11.6.6 privacy
    /// note). Persisted to the server's view of "this user" only;
    /// stored locally just in @State for this page session.
    @State private var identify: Bool = false
    @State private var showClearCacheConfirm: Bool = false

    // /file/ download state — mirrors NomadScreen.kt's pendingFile +
    // fileInFlight pair. The .fileExporter sheet only opens once we
    // have the bytes in memory (can't pre-launch with placeholder
    // content because SwiftUI needs the FileDocument).
    @State private var fileInFlightPath: String? = nil
    @State private var pendingDownload: NomadFileDocument? = nil
    @State private var fileError: String? = nil

    init(
        node: StoredDestination,
        initialPath: String = "/page/index.mu",
        initialPostData: [String: String]? = nil
    ) {
        self.node = node
        _currentHash = State(initialValue: node.hash)
        _path = State(initialValue: initialPath)
        _currentPagePostData = State(initialValue: initialPostData)
        let name = node.effectiveDisplayName
        _currentTitle = State(initialValue: name.isEmpty ? "(unnamed)" : name)
    }

    enum PageState {
        case loading
        case loaded(String)
        case error(String)
    }

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 8) {
                // Address row. The path was already shown here; making
                // it a control is what gives "go somewhere else" a home
                // (#55) — upstream's ctrl-U with a place to tap.
                //
                // It shows `<hash>:/path` — the whole address rather
                // than half of it, the same string Share emits and the
                // dialog accepts. The hash is abbreviated 8…8 as it is
                // everywhere else in the app so the row stays one line
                // and the path, the half that changes as you browse,
                // stays visible. The dialog still opens on the path
                // alone, which is what editing usually means.
                Button {
                    urlDraft = path
                    urlError = nil
                    showUrlDialog = true
                } label: {
                    HStack(spacing: 6) {
                        Text("\(shortHash(currentHash)):\(path)")
                            .font(.caption.monospaced())
                            .foregroundStyle(.secondary)
                            .lineLimit(1)
                            .truncationMode(.tail)
                        Spacer()
                        Image(systemName: "pencil")
                            .font(.caption)
                            .foregroundStyle(.secondary)
                    }
                    .padding(.horizontal, 10)
                    .padding(.vertical, 6)
                    .overlay(
                        RoundedRectangle(cornerRadius: 8)
                            .stroke(Color.secondary.opacity(0.35), lineWidth: 1)
                    )
                }
                .buttonStyle(.plain)

                // The identify toggle moved into the overflow menu, so
                // its state gets said out loud here. Only when on:
                // anonymous is the default and needs no announcement.
                if identify {
                    HStack(spacing: 4) {
                        Image(systemName: "lock.fill")
                            .font(.caption2)
                        Text("Identifying to this node")
                            .font(.caption)
                    }
                    .foregroundStyle(Color.accentColor)
                }

                switch pageState {
                case .loading:
                    HStack {
                        ProgressView()
                        Text("Establishing link and requesting \(path)…")
                            .font(.callout)
                    }
                    .padding(.vertical)
                case .loaded(let source):
                    MicronView(
                        source: source,
                        onLinkClick: { target, label in handleLinkClick(target, label: label) },
                        onLinkClickWithFields: { target, data in
                            // Form-submit link tap. v1.2.17 /
                            // ios-v1.0.80: dispatch on the form
                            // target's *kind*, not just its path,
                            // so a cross-node form action
                            // (`<32hex>:/page/q.mu`, what MeshChat
                            // and NomadSearch emit) doesn't silently
                            // get collapsed to a self-submit on the
                            // current page. parseFormSubmitTarget
                            // returns a sealed enum with .sameNode /
                            // .crossNode / .self cases; handler:
                            //   - sameNode: pushHistory + set path
                            //     + submit (prior behavior).
                            //   - crossNode: resolve / add manual
                            //     stub if unknown (mirrors
                            //     handleLinkClick's CrossNode
                            //     branch), pushHistory, swap
                            //     currentHash + currentTitle + path,
                            //     then submit on the new dest.
                            //   - self: just submit; no nav.
                            let parsed = LinkTargetKt.parseFormSubmitTarget(
                                currentPath: path, target: target)
                            if let same = parsed as? FormSubmitTarget.SameNode {
                                pushHistory()
                                path = same.path
                                submit(data: data)
                            } else if let cross = parsed as? FormSubmitTarget.CrossNode {
                                if !store.allDestinations.contains(where: { ($0.hash as String) == cross.destHashHex }) {
                                    store.addLinkedDestination(
                                        hashHex: cross.destHashHex,
                                        nameHint: ""
                                    )
                                    store.requestPath(hashHex: cross.destHashHex)
                                }
                                pushHistory()
                                moveToNode(cross.destHashHex)
                                if let live = store.allDestinations.first(where: { ($0.hash as String) == cross.destHashHex }) {
                                    let name = live.effectiveDisplayName
                                    currentTitle = name.isEmpty ? "(unnamed)" : name
                                }
                                path = cross.path
                                submit(data: data)
                            } else {
                                // Self / empty / lxmf / unparseable:
                                // submit against the current page,
                                // no nav change, no history push.
                                submit(data: data)
                            }
                        },
                        // Argument order must match the property order in
                        // MicronView — Swift's memberwise init is
                        // positional even when every label is written out.
                        fetchPartial: { url, data in await fetchPartial(url: url, data: data) }
                    )
                case .error(let msg):
                    Text(msg)
                        .font(.callout)
                        .foregroundStyle(.red)
                }

                // /file/ download status banner. Sits above the page
                // body so the user retains reading context while the
                // download progresses. The .fileExporter sheet pops
                // once we have the bytes; success is implicit (sheet
                // appears). Failure surfaces here with a dismiss
                // button.
                if let inflight = fileInFlightPath {
                    HStack(spacing: 8) {
                        ProgressView().scaleEffect(0.7)
                        Text("Downloading \(inflight.components(separatedBy: "/").last ?? "file")…")
                            .font(.caption)
                    }
                    .padding(.horizontal, 12)
                    .padding(.vertical, 8)
                    .background(Color.gray.opacity(0.15))
                } else if let err = fileError {
                    HStack(spacing: 8) {
                        Text(err)
                            .font(.caption)
                            .foregroundStyle(.red)
                        Spacer()
                        Button {
                            fileError = nil
                        } label: {
                            Image(systemName: "xmark.circle.fill")
                                .foregroundStyle(.secondary)
                        }
                    }
                    .padding(.horizontal, 12)
                    .padding(.vertical, 8)
                    .background(Color.red.opacity(0.08))
                }
            }
            .padding()
        }
        // .fileExporter pops once pendingDownload is set with the
        // bytes + filename returned from fetchNomadFileBridge. User
        // picks a destination (Files app, iCloud Drive, Dropbox via
        // extension, etc.), iOS writes via FileDocument.fileWrapper.
        .fileExporter(
            isPresented: Binding(
                get: { pendingDownload != nil },
                set: { if !$0 { pendingDownload = nil; fileInFlightPath = nil } }
            ),
            document: pendingDownload,
            contentType: .data,
            defaultFilename: pendingDownload?.filename ?? "download"
        ) { result in
            pendingDownload = nil
            fileInFlightPath = nil
            if case .failure(let err) = result {
                fileError = "Couldn't save file: \(err.localizedDescription)"
            }
        }
        // Scrolling the page (or any rich-Micron form input list)
        // dismisses the keyboard. .interactively so the keyboard
        // tracks the swipe — feels less abrupt than .immediately
        // when the user is reading a long page mid-typing.
        .scrollDismissesKeyboard(.interactively)
        .keyboardDoneToolbar()
        .navigationTitle(currentTitle)
        .navigationBarTitleDisplayMode(.inline)
        // Take over the leading back-button slot — the natural Back
        // tap should pop our in-page history (one nav step within the
        // node) first, only falling through to the NavigationStack
        // pop (back to the directory) when history is empty. Tester
        // report (2026-05-21): "search engine — when I click a
        // result it goes to the linked page, but Back takes me to
        // the list of nomad pages instead of back to the search
        // results." That was the system back arrow popping the whole
        // page view; this hides it.
        .navigationBarBackButtonHidden(true)
        .toolbar {
            ToolbarItem(placement: .topBarLeading) {
                Button {
                    if let prior = history.popLast() {
                        // Where we are becomes where Forward returns to,
                        // POST data included.
                        forward.append(NomadHistoryEntry(
                            hash: currentHash, title: currentTitle, path: path,
                            postData: currentPagePostData,
                        ))
                        moveToNode(prior.hash)
                        currentTitle = prior.title
                        path = prior.path
                        // Replay the form submit if the prior page
                        // was POST-driven; otherwise re-issue as a
                        // plain GET. v1.2.15 / ios-v1.0.79 fix.
                        if let data = prior.postData {
                            submit(data: data)
                        } else {
                            fetch()
                        }
                    } else {
                        // No more in-page history — fall back to
                        // popping the NavigationStack so the user
                        // exits to the directory.
                        dismiss()
                    }
                } label: {
                    Image(systemName: "chevron.backward")
                }
            }
            ToolbarItem(placement: .topBarLeading) {
                // Forward, upstream ctrl-F. Disabled — not hidden — so
                // the toolbar doesn't reflow every time Back is used.
                Button { navigateForward() } label: {
                    Image(systemName: "chevron.forward")
                }
                .disabled(forward.isEmpty)
            }
            ToolbarItemGroup(placement: .topBarTrailing) {
                Button { fetch() } label: { Image(systemName: "arrow.clockwise") }

                // Everything but Reload lives in the overflow menu.
                // Five trailing buttons crowded the title out on a
                // phone, and Forward needed room in the leading slot;
                // the identify toggle moved in here with the rest. Its
                // STATE did not move — the header draws an "Identifying
                // to this node" line whenever it is on, which is the
                // part that matters (SPEC §11.6.6).
                Menu {
                    Button {
                        urlDraft = path
                        urlError = nil
                        showUrlDialog = true
                    } label: {
                        Label("Go to page…", systemImage: "pencil")
                    }

                    Button {
                        identify.toggle()
                        fetch()
                    } label: {
                        Label(
                            identify ? "Stop identifying" : "Identify to this node",
                            systemImage: "lock.fill"
                        )
                    }

                    Button {
                        store.toggleFavorite(hash: currentHash, favorite: !liveFavorite)
                    } label: {
                        Label(
                            liveFavorite ? "Remove from favorites" : "Add to favorites",
                            systemImage: liveFavorite ? "star.fill" : "star"
                        )
                    }

                    // Share — hands the upstream-NomadNet cross-node
                    // link format `<destHash>:/path` (Browser.py:248)
                    // to the system share sheet. Pasteable into any
                    // NomadNet client.
                    ShareLink(item: "\(currentHash):\(path)") {
                        Label("Share this page", systemImage: "square.and.arrow.up")
                    }

                    Button(role: .destructive) {
                        showClearCacheConfirm = true
                    } label: {
                        Label("Clear cached pages", systemImage: "tray.and.arrow.down")
                    }
                } label: {
                    Image(systemName: "ellipsis.circle")
                }
            }
        }
        .alert("Go to page", isPresented: $showUrlDialog) {
            TextField("Path or link", text: $urlDraft)
                .textInputAutocapitalization(.never)
                .autocorrectionDisabled()
            Button("Go") { goToTypedUrl() }
            Button("Cancel", role: .cancel) { urlError = nil }
        } message: {
            Text(urlError ?? "On this node. Paste a <hash>:/path link to jump to another node.")
        }
        .alert("Clear cached pages?", isPresented: $showClearCacheConfirm) {
            Button("Clear", role: .destructive) {
                store.clearNomadCache(destHash: currentHash)
            }
            Button("Cancel", role: .cancel) { }
        } message: {
            Text("Removes every cached page from \(currentTitle) on this device. Next fetch will hit the network. The cache is local only.")
        }
        // `.task` runs again each time this page reappears, such as on
        // a tab switch. Only the first run loads, so returning doesn't
        // repeat a form post or search, or re-fetch a page already shown.
        // After that, only a failed plain GET retries.
        .task {
            if hasStartedFirstLoad {
                if case .error = pageState, currentPagePostData == nil { fetch() }
                return
            }
            hasStartedFirstLoad = true
            // A page reached by POST has to be loaded by POST: as a plain
            // GET, search results would come back as the empty form.
            if let data = currentPagePostData { submit(data: data) } else { fetch() }
        }
    }

    /// Live favorite flag for this node — re-derived on every render
    /// from the store's published destinations so the toolbar star
    /// updates immediately after toggleFavorite persists. Falls back
    /// to the initial `node.favorite` if the row isn't in the live
    /// list yet (e.g. straight after a deletion-undo).
    ///
    /// `as String` disambiguates against NSObject's inherited `hash:
    /// Int` — Kotlin/Native exports StoredDestination as an NSObject
    /// subclass, so the closure sees both the Kotlin `hash: String`
    /// field and the inherited `hash: Int` and the closure body
    /// becomes ambiguous. Same fix MessagesView.swift uses on the
    /// `path.append(dest.hash as String)` call site.
    private var liveFavorite: Bool {
        let target = currentHash
        if let d = store.allDestinations.first(where: { ($0.hash as String) == target }) {
            return d.favorite
        }
        // A cross-node hop to a node not yet in the live list — fall
        // back to the entry node's flag only when we're still on it.
        return target == (node.hash as String) ? node.favorite : false
    }

    /// Dispatch an in-page micron link tap through the shared
    /// `parseLinkTarget` (commonMain) — the same routing Android's
    /// NomadScreen uses. Same-node paths navigate (or download for
    /// `/file/`), cross-node links swap the browsed node, `lxmf@`
    /// links open a conversation, and anything unparseable surfaces
    /// as an error rather than a silent no-op.
    private func handleLinkClick(_ target: String, label: String = "") {
        let parsed = LinkTargetKt.parseLinkTarget(raw: target)
        if let same = parsed as? LinkTarget.SameNode {
            if same.path.hasPrefix("/file/") {
                downloadFile(path: same.path)
            } else {
                pushHistory()
                path = same.path
                fetch()
            }
        } else if let cross = parsed as? LinkTarget.CrossNode {
            followCrossNode(hash: cross.destHashHex, path: cross.path, nameHint: label)
        } else if let lxmf = parsed as? LinkTarget.Lxmf {
            // Resolve / create the contact so it shows in Messages,
            // then route through openContact (the same deep-link
            // signal a notification tap uses). Mirrors Android's
            // LinkTarget.Lxmf branch.
            if !store.allDestinations.contains(where: { ($0.hash as String) == lxmf.destHashHex }) {
                store.addLinkedDestination(hashHex: lxmf.destHashHex, nameHint: "")
            }
            store.toggleFavorite(hash: lxmf.destHashHex, favorite: true)
            store.openContact(hash: lxmf.destHashHex)
        } else if let room = parsed as? LinkTarget.RrcRoom {
            // An RRC room link inside a page is still a room link: hand
            // it to the Rooms tab rather than trying to fetch it as a
            // page. Android has done this since the `rrc` shorthand
            // landed; iOS reached here and reported "Unrecognized link",
            // so a room link on a NomadNet page was inert on this
            // platform only.
            store.openRrcRoomFromLink(hubHash: room.hubDestHashHex, room: room.room)
        } else if let hub = parsed as? LinkTarget.RrcHub {
            // A hub with no room names a place to connect to, not a
            // room to join (`rrc-room-links.md` §3).
            store.addRrcHubFromLink(hubDestHash: hub.hubDestHashHex)
        } else if let anchor = parsed as? LinkTarget.Anchor {
            // MicronView owns the scroll view and handles anchors it can
            // resolve; reaching here means the page declares no such
            // anchor. Upstream puts "Unknown anchor: #name" in its
            // footer (Browser.py:333-336) — say the same rather than
            // letting the tap look dead.
            pageState = .error("No anchor #\(anchor.name) on this page")
        } else if let partial = parsed as? LinkTarget.PartialRefresh {
            pageState = .error(
                "No partial named \(partial.ids.joined(separator: ", ")) on this page")
        } else {
            pageState = .error("Unrecognized link: \(target)")
        }
    }

    /// Push the current (node, title, path, postData) onto the
    /// history stack before an in-page navigation, so the leading-
    /// edge Back button can walk it and replay POST submits.
    private func pushHistory() {
        history.append(NomadHistoryEntry(
            hash: currentHash, title: currentTitle, path: path,
            postData: currentPagePostData,
        ))
        forward.removeAll()
    }

    /// Forward, the mirror of the Back button: restore what Back parked,
    /// pushing the current page onto the Back stack on the way.
    /// Deliberately does not go through `pushHistory()`, which would
    /// clear the very stack we are reading.
    private func navigateForward() {
        guard let next = forward.popLast() else { return }
        history.append(NomadHistoryEntry(
            hash: currentHash, title: currentTitle, path: path,
            postData: currentPagePostData,
        ))
        moveToNode(next.hash)
        currentTitle = next.title
        path = next.path
        if let data = next.postData { submit(data: data) } else { fetch() }
    }

    /// Dispatch whatever was typed into the "Go to page" field through
    /// the same `parseLinkTarget` a tapped link uses — one parser, one
    /// set of rules, and the same path-length / control-character / `..`
    /// rejections. Upstream routes its URL dialog through `handle_link`
    /// for exactly this reason.
    private func goToTypedUrl() {
        let entered = urlDraft.trimmingCharacters(in: .whitespaces)
        let parsed: LinkTarget? = entered.isEmpty ? nil : LinkTargetKt.parseLinkTarget(raw: entered)
        guard let parsed = parsed, !(parsed is LinkTarget.Unknown) else {
            urlError = "Not a valid path or link. Try /page/index.mu"
            // Re-present once this alert has finished dismissing —
            // setting it synchronously inside the button action races
            // with the dismissal and the alert never comes back.
            Task { @MainActor in
                try? await Task.sleep(nanoseconds: 150_000_000)
                showUrlDialog = true
            }
            return
        }
        urlError = nil
        // Re-entering the path we are on means "load it again"; going
        // through handleLinkClick would push a history entry pointing at
        // the page we never left.
        if let same = parsed as? LinkTarget.SameNode, same.path == path {
            fetch()
        } else {
            handleLinkClick(entered)
        }
    }

    /// Change the node being browsed. Every change goes through here
    /// because identifying is consent given to one node: carried along,
    /// a link on that node's page could reveal the user's long-term
    /// identity to any other node (SPEC §11.6.6).
    private func moveToNode(_ hash: String) {
        if hash != currentHash { identify = false }
        currentHash = hash
    }

    /// Follow a cross-node link: swap the browsed destination to
    /// [hash] and load [newPath]. If the target node isn't known
    /// yet, add a manual stub so it lands in the Nodes list and the
    /// engine can path-discover it; `fetchNomadPageBridge` re-primes
    /// the path before LINKREQ regardless. Mirrors Android's
    /// resolveOrPrepareDestination + CrossNode branch.
    private func followCrossNode(hash: String, path newPath: String, nameHint: String = "") {
        pushHistory()
        let known = store.allDestinations.first { ($0.hash as String) == hash }
        if known == nil {
            store.addLinkedDestination(hashHex: hash, nameHint: nameHint)
            // Fire-and-forget path request so the reply lands while the
            // user waits for fetch() — matches Android resolveOrPrepareDestination.
            store.requestPath(hashHex: hash)
        }
        moveToNode(hash)
        if let name = known?.effectiveDisplayName, !name.isEmpty {
            currentTitle = name
        } else {
            currentTitle = String(hash.prefix(8)) + "…"
        }
        path = newPath
        fetch()
    }

    private func fetch() {
        pageState = .loading
        // GET wipes any prior page's POST data — the response we're
        // about to render came from no form input.
        currentPagePostData = nil
        Task {
            do {
                let r = try await IosEngineFactoryKt.fetchNomadPageBridge(
                    engine: store.engine,
                    destinationHash: currentHash,
                    path: path,
                    identify: identify
                )
                if let src = r.source {
                    pageState = .loaded(src)
                } else {
                    pageState = .error(r.errorMessage ?? "Unknown error")
                }
            } catch {
                pageState = .error("\(error)")
            }
        }
    }

    /// Tap on a `/file/<...>` link — fetches the file bytes + server-
    /// supplied filename via fetchNomadFileBridge, then surfaces a
    /// .fileExporter sheet so the user picks a save destination.
    /// Concurrent taps are ignored while one's in flight (mirrors
    /// the Android NomadScreen fileInFlight gate).
    private func downloadFile(path filePath: String) {
        if fileInFlightPath != nil { return }  // serialize taps
        fileInFlightPath = filePath
        fileError = nil
        Task {
            do {
                let r = try await IosEngineFactoryKt.fetchNomadFileBridge(
                    engine: store.engine,
                    destinationHash: currentHash,
                    path: filePath,
                    identify: identify
                )
                if let bytes = r.bytes, let filename = r.filename {
                    // Copy KotlinByteArray → Data, same byte-by-byte
                    // pattern as identity export / image send. K/N
                    // doesn't expose a fast bulk copy through the
                    // Swift bridge.
                    let count = Int(bytes.size)
                    var data = Data(count: count)
                    for i in 0..<count {
                        data[i] = UInt8(bitPattern: bytes.get(index: Int32(i)))
                    }
                    pendingDownload = NomadFileDocument(data: data, filename: filename)
                } else {
                    fileError = r.errorMessage ?? "File fetch failed"
                    fileInFlightPath = nil
                }
            } catch {
                fileError = "File fetch threw: \(error)"
                fileInFlightPath = nil
            }
        }
    }

    /// Fetch one `` `{url} `` partial from the node currently being
    /// browsed and hand back its micron body.
    ///
    /// ios-v1.0.105: iOS never passed a fetcher at all, so every
    /// partial on every page sat at "⧖ Loading …" forever while Android
    /// rendered it — the live chat / status panels real community pages
    /// are built out of simply never appeared. The engine reuses the
    /// active link for the host page, so this costs no extra handshake.
    private func fetchPartial(url: String, data: [String: String]) async -> String? {
        do {
            let r = try await IosEngineFactoryKt.fetchNomadPageWithDataBridge(
                engine: store.engine,
                destinationHash: currentHash,
                path: url,
                identify: identify,
                data: data
            )
            return r.source
        } catch {
            return nil
        }
    }

    /// POST a form-submit dict (`field_<name>` / `var_<k>` entries
    /// collected from the user's input fields by the MicronView link-
    /// tap handler) and render the response. Same engine call as
    /// fetch() but routed through the with-data bridge so the
    /// envelope's [2] element carries the dict instead of `nil`.
    private func submit(data: [String: String]) {
        pageState = .loading
        // Record the POST data that produced this page so a later
        // pushHistory() captures it onto the entry and Back can
        // replay the submit instead of reverting to an empty GET.
        currentPagePostData = data
        Task {
            do {
                let r = try await IosEngineFactoryKt.fetchNomadPageWithDataBridge(
                    engine: store.engine,
                    destinationHash: currentHash,
                    path: path,
                    identify: identify,
                    data: data
                )
                if let src = r.source {
                    pageState = .loaded(src)
                } else {
                    pageState = .error(r.errorMessage ?? "Unknown error")
                }
            } catch {
                pageState = .error("\(error)")
            }
        }
    }
}

// (Plain-text micron stripper retired — full MicronView now lives in
// MicronView.swift and renders headings, paragraphs, fields, tables,
// partials, and form-submit links to parity with Android.)

/// FileDocument wrapper for a NomadNet `/file/` download. Carries
/// the bytes + the server-supplied filename through SwiftUI's
/// `.fileExporter` so the user picks a save destination (Files app,
/// iCloud Drive, Dropbox, etc.) and iOS writes the bytes via
/// `fileWrapper(configuration:)`. Same shape as `RmidDocument` in
/// SettingsView for identity export.
///
/// The `filename` field is the suggested default in the exporter
/// dialog; the user can rename before saving. `data` is the raw
/// file bytes (metadata prefix already stripped by
/// `Resource.assemble`).
struct NomadFileDocument: FileDocument {
    static var readableContentTypes: [UTType] { [.data] }
    var data: Data
    var filename: String

    init(data: Data, filename: String) {
        self.data = data
        self.filename = filename
    }

    init(configuration: ReadConfiguration) throws {
        // /file/ downloads only flow one direction (server → us); we
        // never read FileDocuments back from disk via this path.
        // Throw so SwiftUI surfaces a clear error if someone wires
        // read-mode by mistake.
        throw CocoaError(.fileReadUnsupportedScheme)
    }

    func fileWrapper(configuration: WriteConfiguration) throws -> FileWrapper {
        FileWrapper(regularFileWithContents: data)
    }
}
