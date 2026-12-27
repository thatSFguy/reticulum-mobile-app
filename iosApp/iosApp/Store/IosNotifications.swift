// SPDX-License-Identifier: AGPL-3.0-only
//
// Notification surface for incoming LXMF messages on iOS — the iOS
// peer of Android's ReticulumService.showIncomingMessageNotification.
//
// When the engine emits a MessageReceived event (link delivery proof
// landed, message decrypted, signature verified-or-not), this helper
// posts a UNNotificationRequest. The request fires whether the app
// is foreground or backgrounded; iOS shows a banner + adds a row to
// Notification Center either way.
//
// Tap-to-open: the request's userInfo carries the contactHash. The
// AppDelegate's UNUserNotificationCenterDelegate.didReceive handler
// pushes that hash into ReticulumStore.openContactEvent, which the
// existing MessagesView observer responds to by routing into the
// conversation. Same end behavior as Android's intent extra path.
//
// First-launch permission prompt: requested lazily on the first
// post() call rather than at app start, so users don't see an
// unexplained "wants to send notifications" alert before they've
// tried sending or receiving a message.

import Foundation
import Shared
import UIKit
import UserNotifications

@MainActor
final class IosNotifications: NSObject {

    static let shared = IosNotifications()

    /// userInfo key carrying the sender's destination hash so the
    /// AppDelegate can route a tap to the matching conversation.
    static let userInfoContactHash = "contactHash"

    /// userInfo keys for a Relay Chat room notification, so a tap can
    /// route to the room it came from.
    static let userInfoRrcHub = "rrcHub"
    static let userInfoRrcRoom = "rrcRoom"

    private var hasRequestedAuth: Bool = false
    private var authorized: Bool = false

    /// Stash for the most recent tap that arrived before the store was
    /// ready to consume it. The ReticulumStore polls this on init and
    /// drains it into `openContactEvent`. Without this, a launch-from-
    /// notification (cold start) loses the deep-link.
    private(set) var pendingDeepLink: String? = nil

    private override init() {
        super.init()
    }

    /// Wire UNUserNotificationCenter's delegate to self so banner
    /// presentation works while the app is in the foreground (default
    /// iOS behavior is to NOT show a banner if the app is foreground —
    /// we override that, since the user being in another tab is just
    /// as much "they need to know" as the app being backgrounded).
    func install() {
        UNUserNotificationCenter.current().delegate = self
    }

    /// Post a notification for an incoming LXMF message. Idempotent
    /// per messageId — re-posting a duplicate (engine retry, etc.)
    /// just refreshes the existing row instead of stacking.
    func post(_ info: IncomingMessageInfo) {
        ensureAuthorized { ok in
            guard ok else { return }
            self.deliver(info)
        }
    }

    /// Post a notification for a Relay Chat room message.
    ///
    /// The identifier is stable per ROOM, not per message: a second
    /// message in a room refreshes the existing row instead of
    /// stacking, which is what Android's per-room notification id does
    /// and what keeps a busy room from burying everything else.
    func postRoom(_ info: RoomMessageInfo) {
        ensureAuthorized { ok in
            guard ok else { return }
            self.deliverRoom(info)
        }
    }

    /// Clear whatever is posted for one room — called when it opens,
    /// since the user is now looking at the thing being announced.
    func cancelRoom(hubHash: String, room: String) {
        let id = Self.roomIdentifier(hubHash: hubHash, room: room)
        let center = UNUserNotificationCenter.current()
        center.removeDeliveredNotifications(withIdentifiers: [id])
        center.removePendingNotificationRequests(withIdentifiers: [id])
    }

    /// Stash for a room tap that arrived before the store could take
    /// it — the cold-start case, same as `pendingDeepLink`.
    private(set) var pendingRoomDeepLink: (hub: String, room: String)? = nil

    func consumePendingRoomDeepLink() -> (hub: String, room: String)? {
        let v = pendingRoomDeepLink
        pendingRoomDeepLink = nil
        return v
    }

    /// Drain the pending deep-link (if any). Called by ReticulumStore
    /// on init to handle launch-from-notification.
    func consumePendingDeepLink() -> String? {
        let hash = pendingDeepLink
        pendingDeepLink = nil
        return hash
    }

    /// Set the home-screen app-icon badge to the given count.
    /// Caller (ReticulumStore.pushAppBadge) sums unread direct messages
    /// (per-contact, against each contact's lastSeen timestamp) and
    /// unread Relay Chat room messages; this helper just pushes the
    /// value to iOS.
    ///
    /// Uses the iOS 16+ setBadgeCount API; the app's deploymentTarget
    /// (project.yml) is 17.0 so the fallback applicationIconBadgeNumber
    /// path isn't strictly required, but keeping the API choice in one
    /// place lets us flip if we ever lower the target.
    func setBadge(_ count: Int) {
        UNUserNotificationCenter.current().setBadgeCount(max(0, count)) { _ in }
    }

    // MARK: - Private

    private func ensureAuthorized(_ then: @escaping (Bool) -> Void) {
        if authorized { then(true); return }
        if hasRequestedAuth {
            // Authorization was previously requested and we got back
            // false. Don't keep nagging — just skip the post.
            then(false); return
        }
        hasRequestedAuth = true
        UNUserNotificationCenter.current().requestAuthorization(options: [.alert, .sound, .badge]) { ok, _ in
            Task { @MainActor in
                self.authorized = ok
                then(ok)
            }
        }
    }

    static func roomIdentifier(hubHash: String, room: String) -> String {
        "rrc-\(hubHash)/\(room)"
    }

    private func deliverRoom(_ info: RoomMessageInfo) {
        let content = UNMutableNotificationContent()
        content.title = info.mention ? "Mentioned in #\(info.room)" : "#\(info.room)"
        if let hubName = info.hubName, !hubName.isEmpty {
            content.subtitle = hubName
        }
        content.body = String(info.body.prefix(200))
        content.sound = .default
        content.userInfo = [
            Self.userInfoRrcHub: info.hubHash,
            Self.userInfoRrcRoom: info.room,
        ]
        let request = UNNotificationRequest(
            identifier: Self.roomIdentifier(hubHash: info.hubHash, room: info.room),
            content: content,
            trigger: nil
        )
        UNUserNotificationCenter.current().add(request) { _ in }
    }

    private func deliver(_ info: IncomingMessageInfo) {
        let content = UNMutableNotificationContent()
        content.title = info.verified ? "New message" : "Unverified message"
        // Cap body at 200 chars to keep notification UI legible — the
        // full content is in the in-app conversation view.
        let preview = String(info.content.prefix(200))
        content.body = preview
        content.sound = .default
        content.userInfo = [Self.userInfoContactHash: info.contactHash]

        // Per-message badge is intentionally NOT set here — the
        // accurate count is computed by ReticulumStore.recomputeUnread
        // Badge after this post() returns, summing per-contact unread
        // since lastSeen. Setting content.badge here too would race
        // with the recompute and could leave the icon showing a stale
        // value briefly while the app is backgrounded. The recompute
        // path fires for every incoming event and converges fast.

        // Single per-message notification id keyed off the engine's
        // messageId so a re-emitted MessageReceived (rare; engine
        // dedups but be defensive) refreshes in place rather than
        // stacking. Same shape as Android's
        // NOTIFICATION_ID_MESSAGE_BASE + msgId scheme.
        let identifier = "lxmf-\(info.messageId)"
        let request = UNNotificationRequest(identifier: identifier, content: content, trigger: nil)
        UNUserNotificationCenter.current().add(request) { _ in
            // Errors here are benign — usually "notifications are
            // disabled". Don't surface; the user already saw the
            // permission prompt and chose.
        }
    }
}

// MARK: - UNUserNotificationCenterDelegate

extension IosNotifications: UNUserNotificationCenterDelegate {

    /// Called when a notification arrives while the app is FOREGROUND.
    /// Default iOS behavior is to suppress; we explicitly opt to show
    /// the banner so a user in the Nodes / Settings / Nomad tab still
    /// sees that an LXMF message just landed in Messages.
    nonisolated func userNotificationCenter(
        _ center: UNUserNotificationCenter,
        willPresent notification: UNNotification,
        withCompletionHandler completionHandler: @escaping (UNNotificationPresentationOptions) -> Void
    ) {
        completionHandler([.banner, .sound, .list])
    }

    /// Tap or action on a delivered notification. Stash the hash on
    /// pendingDeepLink; if the store is already alive (warm tap) it
    /// drains immediately via consumePendingDeepLink. If this was a
    /// cold launch, the store's init runs next and picks it up.
    nonisolated func userNotificationCenter(
        _ center: UNUserNotificationCenter,
        didReceive response: UNNotificationResponse,
        withCompletionHandler completionHandler: @escaping () -> Void
    ) {
        let info = response.notification.request.content.userInfo
        let hash = info[Self.userInfoContactHash] as? String
        let rrcHub = info[Self.userInfoRrcHub] as? String
        let rrcRoom = info[Self.userInfoRrcRoom] as? String
        Task { @MainActor in
            if let hash = hash {
                self.pendingDeepLink = hash
                NotificationCenter.default.post(
                    name: .reticulumOpenContact,
                    object: nil,
                    userInfo: [Self.userInfoContactHash: hash]
                )
            }
            if let rrcHub, let rrcRoom {
                self.pendingRoomDeepLink = (hub: rrcHub, room: rrcRoom)
                NotificationCenter.default.post(
                    name: .reticulumOpenRrcRoom,
                    object: nil,
                    userInfo: [Self.userInfoRrcHub: rrcHub, Self.userInfoRrcRoom: rrcRoom]
                )
            }
            completionHandler()
        }
    }
}

extension Notification.Name {
    /// Posted by IosNotifications when the user taps an LXMF
    /// notification. ReticulumStore observes this to set
    /// openContactEvent so MessagesView routes into the conversation.
    static let reticulumOpenContact = Notification.Name("reticulumOpenContact")

    /// Posted when the user taps a Relay Chat room notification.
    /// ReticulumStore observes this and sets `openRrcRoomEvent`, which
    /// RoomsView turns into a push onto its navigation stack.
    static let reticulumOpenRrcRoom = Notification.Name("reticulumOpenRrcRoom")
}

/// One Relay Chat room notification, flattened for the poster.
struct RoomMessageInfo {
    let hubHash: String
    let room: String
    let hubName: String?
    let body: String
    /// Somebody named you — the title says so, and a room set to
    /// "mentions only" allows exactly these through.
    let mention: Bool
}
