// SPDX-License-Identifier: AGPL-3.0-only
//
// Messages tab — one unified, Signal-style conversation list (the UI
// redesign replaced the old Contacts/Inbox split — docs/REDESIGN.md
// §6). Conversations are recency-sorted; pinned ones stick to the top
// under a "Pinned" header, the rest fall under "Recent". A search bar
// filters by name/hash; the refresh icon beside it runs the
// propagation auto-sync. Tap a row to open the conversation;
// long-press opens the shared destination detail sheet.

import Shared
import SwiftUI

struct MessagesView: View {
    @EnvironmentObject private var store: ReticulumStore
    @State private var path = NavigationPath()
    @State private var search: String = ""
    @State private var detailDest: StoredDestination?
    @State private var renameTarget: StoredDestination?
    @State private var pendingDelete: StoredDestination?

    var body: some View {
        NavigationStack(path: $path) {
            VStack(spacing: 0) {
                searchHeader
                if let result = store.propagationSyncResult {
                    Text(result)
                        .font(.caption)
                        .foregroundStyle(.secondary)
                        .frame(maxWidth: .infinity, alignment: .leading)
                        .padding(.horizontal, 16)
                        .padding(.bottom, 6)
                }
                Divider()
                content
            }
            .navigationTitle("Messages")
            .navigationDestination(for: String.self) { hash in
                if let dest = resolve(hash) {
                    ConversationView(contact: dest)
                } else {
                    ContentUnavailableView(
                        "Destination not found",
                        systemImage: "questionmark.circle",
                        description: Text("This destination is no longer in the local store.")
                    )
                }
            }
            .sheet(item: $detailDest) { dest in
                DestinationDetailSheet(
                    dest: dest,
                    onMessage: { hash in
                        detailDest = nil
                        path.append(hash)
                    },
                    onOpenAsRrcHub: nil,
                    onRename: { d in
                        detailDest = nil
                        presentAfterDismiss { renameTarget = d }
                    },
                    onToggleFavorite: { hash, fav in
                        detailDest = nil
                        store.toggleFavorite(hash: hash, favorite: fav)
                    },
                    onDelete: { d in
                        detailDest = nil
                        presentAfterDismiss { pendingDelete = d }
                    },
                    pinned: store.pinnedHashes.contains(dest.hash),
                    onTogglePin: { hash, p in
                        detailDest = nil
                        store.setPinned(hash: hash, pinned: p)
                    }
                )
            }
            .sheet(item: $renameTarget) { dest in
                NicknameEditSheet(target: dest) { newLabel in
                    store.setUserLabel(hash: dest.hash, label: newLabel)
                    renameTarget = nil
                }
            }
            .alert(
                "Delete this destination?",
                isPresented: Binding(
                    get: { pendingDelete != nil },
                    set: { if !$0 { pendingDelete = nil } }
                ),
                presenting: pendingDelete
            ) { dest in
                Button("Delete", role: .destructive) {
                    store.deleteDestinationAndMessages(hash: dest.hash)
                    pendingDelete = nil
                }
                Button("Cancel", role: .cancel) { pendingDelete = nil }
            } message: { dest in
                let name = dest.effectiveDisplayName.isEmpty ? "(unnamed)" : dest.effectiveDisplayName
                Text("Removes \(name) from local storage along with all message history. If they announce again later they'll reappear in Nodes (without prior history).")
            }
        }
        // Tap-to-message deep-link from the Nodes tab. ContentView
        // already switched the tab; we just push the conversation.
        .onChange(of: store.openContactEvent) { _, new in
            guard let event = new else { return }
            if !path.isEmpty { path.removeLast(path.count) }
            path.append(event.hash)
        }
    }

    // ---- Header — search field + propagation refresh ------------------

    private var searchHeader: some View {
        HStack(spacing: 8) {
            HStack {
                Image(systemName: "magnifyingglass").foregroundStyle(.secondary)
                TextField("Search conversations", text: $search)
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
            .clipShape(RoundedRectangle(cornerRadius: 20))

            Button {
                store.syncPropagationAuto()
            } label: {
                if store.propagationSyncing {
                    ProgressView()
                } else {
                    Image(systemName: "arrow.clockwise")
                        .foregroundStyle(Color.accentColor)
                }
            }
            .disabled(store.propagationSyncing)
        }
        .padding(.horizontal, 12)
        .padding(.vertical, 8)
    }

    // ---- List ---------------------------------------------------------

    @ViewBuilder
    private var content: some View {
        let rows = filteredConversations
        if rows.isEmpty {
            if search.isEmpty {
                ContentUnavailableView(
                    "No conversations yet",
                    systemImage: "envelope",
                    description: Text("Open a node on the Nodes tab and tap Message to start a conversation.")
                )
            } else {
                ContentUnavailableView(
                    "No matches",
                    systemImage: "magnifyingglass",
                    description: Text("No conversations match “\(search)”.")
                )
            }
        } else {
            let pinned = rows.filter { store.pinnedHashes.contains($0.hash) }
            let recent = rows.filter { !store.pinnedHashes.contains($0.hash) }
            List {
                if pinned.isEmpty {
                    Section {
                        ForEach(recent, id: \.id) { dest in threadRow(dest) }
                    }
                } else {
                    Section("Pinned") {
                        ForEach(pinned, id: \.id) { dest in threadRow(dest) }
                    }
                    Section("Recent") {
                        ForEach(recent, id: \.id) { dest in threadRow(dest) }
                    }
                }
            }
            .listStyle(.plain)
            .scrollDismissesKeyboard(.immediately)
        }
    }

    private func threadRow(_ dest: StoredDestination) -> some View {
        ThreadRow(dest: dest, unread: store.unreadByContact[dest.hash] ?? 0)
            .contentShape(Rectangle())
            .onTapGesture { path.append(dest.hash as String) }
            .onLongPressGesture(minimumDuration: 0.4) { detailDest = dest }
            .swipeActions(edge: .trailing, allowsFullSwipe: false) {
                Button(role: .destructive) {
                    pendingDelete = dest
                } label: { Label("Delete", systemImage: "trash") }
            }
    }

    // ---- Helpers ------------------------------------------------------

    private var filteredConversations: [StoredDestination] {
        let q = search.trimmingCharacters(in: .whitespaces).lowercased()
        guard !q.isEmpty else { return store.conversations }
        return store.conversations.filter { d in
            d.effectiveDisplayName.lowercased().contains(q) ||
                d.hash.lowercased().contains(q)
        }
    }

    private func resolve(_ hash: String) -> StoredDestination? {
        store.conversations.first(where: { $0.hash == hash })
            ?? store.allDestinations.first(where: { $0.hash == hash })
    }

    private func presentAfterDismiss(_ work: @escaping () -> Void) {
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.35, execute: work)
    }
}

private struct ThreadRow: View {
    let dest: StoredDestination
    /// Unread incoming count for this thread (iOS parity with Android
    /// #23). 0 hides the badge.
    var unread: Int = 0

    var body: some View {
        HStack(spacing: 12) {
            Avatar(label: name, seed: dest.hash)
            VStack(alignment: .leading, spacing: 2) {
                Text(name)
                    .font(.body)
                    .foregroundStyle(.primary)
                Text(shortHash(dest.hash))
                    .font(.caption.monospaced())
                    .foregroundStyle(.secondary)
                    .lineLimit(1)
            }
            Spacer()
            if unread > 0 {
                Text(unread > 99 ? "99+" : "\(unread)")
                    .font(.caption2.bold())
                    .foregroundStyle(.white)
                    .padding(.horizontal, 7)
                    .padding(.vertical, 3)
                    .background(Capsule().fill(Color.accentColor))
            }
        }
        .padding(.vertical, 2)
    }

    private var name: String {
        let value = dest.effectiveDisplayName
        // Drop the resolveDisplayName service-type fallback when it
        // bubbles up as a "contact name". When a peer announces
        // without app_data carrying a display name, the shared
        // resolveDisplayName plugs in the KnownDestinations label
        // ("LXMF delivery") so the Nodes tab can distinguish service
        // types. In Messages every entry is by definition an LXMF
        // delivery destination, so the label is misleading noise that
        // makes multiple unnamed peers all look identical. Fall
        // through to the short-hash so distinct unnamed peers stay
        // distinguishable.
        if value.isEmpty || value == dest.appLabel {
            return shortHash(dest.hash)
        }
        return value
    }
}

struct Avatar: View {
    let label: String
    /// Hex hash (or any stable string) used to derive a unique
    /// background colour per destination. See
    /// `shared/.../util/AvatarColors.kt` — Meshtastic-parity algorithm
    /// (rec.601 luminance threshold, RGB seeded from the first 3 hex
    /// bytes, fallback to String.hashCode for non-hex seeds).
    let seed: String

    var body: some View {
        let initials = String(label.prefix(2)).uppercased()
        let colors = AvatarColorsKt.avatarColors(seed: seed)
        let bg = swiftColor(fromArgb: Int(colors.backgroundArgb))
        let fg: Color = colors.useDarkText ? .black : .white
        return ZStack {
            Circle().fill(bg)
            Text(initials)
                .font(.caption.bold())
                .foregroundStyle(fg)
        }
        .frame(width: 34, height: 34)
    }
}

/// Decompose a packed ARGB int into a SwiftUI Color. The alpha byte
/// is always 0xFF for our purposes; we ignore it to keep the helper
/// short.
func swiftColor(fromArgb argb: Int) -> Color {
    let r = Double((argb >> 16) & 0xFF) / 255.0
    let g = Double((argb >> 8) & 0xFF) / 255.0
    let b = Double(argb & 0xFF) / 255.0
    return Color(red: r, green: g, blue: b)
}
