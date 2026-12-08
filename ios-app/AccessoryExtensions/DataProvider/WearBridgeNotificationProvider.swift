import AccessoryNotifications
import AccessoryTransportExtension
import ExtensionFoundation
import Foundation
import ImageIO
import UniformTypeIdentifiers

@main
struct WearBridgeNotificationProvider: AccessoryDataProvider {
    var extensionPoint: AppExtensionPoint {
        Identifier("com.apple.accessory-data-provider")
        Implementing {
            NotificationsForwarding { WatchNotificationHandler() }
        }
    }
}

private final class WatchNotificationHandler: NotificationsForwarding.AccessoryNotificationsHandler, @unchecked Sendable {
    private struct WatchResponse: Decodable {
        let source: String
        let id: String
        let action: String
        let text: String
        let request: UUID
    }

    private struct ResultFrame: Encodable {
        let kind = "result"
        let request: UUID
        let accepted: Bool
    }

    private let lock = NSLock()
    private var session: NotificationsForwarding.Session?
    private var tail: Task<Void, Never>?
    private var responses: [UUID] = []

    func didActivate(for session: NotificationsForwarding.Session) {
        lock.withLock { self.session = session }
    }

    func didInvalidate() {
        lock.withLock {
            session = nil
            tail?.cancel()
            tail = nil
            responses.removeAll()
        }
    }

    func addNotification(_ notification: AccessoryNotification, alertingContext: AlertingContext) async throws -> Bool {
        let reply = notificationFrame(notification).flatMap { enqueue($0) }
        let delivery = enqueueSourceIcon(notification) ?? reply
        await delivery?.value
        // The watch uses ANCS for alerts and this channel for source icons and replies.
        return false
    }

    func updateNotification(_ notification: AccessoryNotification) {
        if let frame = notificationFrame(notification) { enqueue(frame) }
        else { removeNotification(identifier: notification.identifier) }
        enqueueSourceIcon(notification)
    }

    func removeNotification(identifier: AccessoryNotification.Identifier) {
        enqueue(["kind": "remove", "source": identifier.sourceIdentifier, "id": identifier.notificationIdentifier])
    }

    func removeAllNotifications() { enqueue(["kind": "clear"]) }

    func messageHandler(_ message: TransportMessage) {
        guard let reply = try? JSONDecoder().decode(WatchResponse.self, from: message.data),
              !reply.text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty,
              reply.text.utf16.count <= 1000 else { return }
        let current = lock.withLock { () -> NotificationsForwarding.Session? in
            guard let session, !responses.contains(reply.request) else { return nil }
            responses.append(reply.request)
            if responses.count > 64 { responses.removeFirst() }
            return session
        }
        guard let current else { return }
        let response = NotificationResponse(sourceIdentifier: reply.source, notificationIdentifier: reply.id,
                                            actionIdentifier: reply.action, userText: reply.text)
        Task {
            let accepted: Bool
            do {
                try await current.sendResponse(response)
                accepted = true
            } catch {
                accepted = false
            }
            enqueue(ResultFrame(request: reply.request, accepted: accepted))
        }
    }

    private func notificationFrame(_ notification: AccessoryNotification) -> [String: String]? {
        guard let action = notification.actions.first(where: { if case .textInput = $0.type { return true }; return false }) else { return nil }
        let source = notification.identifier.sourceIdentifier
        return ["kind": "notification", "source": source, "id": notification.identifier.notificationIdentifier,
                "app": notification.sourceName, "action": action.identifier,
                "title": String((notification.title ?? "").prefix(80)),
                "body": String((notification.body?.string ?? "").prefix(280))]
    }

    @discardableResult
    private func enqueueSourceIcon(_ notification: AccessoryNotification) -> Task<Void, Never>? {
        let source = notification.identifier.sourceIdentifier
        guard let icon = notification.sourceIcon else {
            return enqueue(["kind": "icon_status", "source": source, "status": "missing"])
        }
        guard let image = sourceIconPNG(icon) else {
            return enqueue(["kind": "icon_status", "source": source, "status": "unusable"])
        }
        return enqueue(["kind": "icon", "source": source, "image": image.base64EncodedString()])
    }

    private func sourceIconPNG(_ icon: AccessoryNotification.File) -> Data? {
        guard icon.url.isFileURL, icon.type.conforms(to: .image),
              let source = CGImageSourceCreateWithURL(icon.url as CFURL, nil) else { return nil }
        for size in [48, 32, 24] {
            let options = [kCGImageSourceCreateThumbnailFromImageAlways: true,
                           kCGImageSourceCreateThumbnailWithTransform: true,
                           kCGImageSourceThumbnailMaxPixelSize: size] as CFDictionary
            guard let thumbnail = CGImageSourceCreateThumbnailAtIndex(source, 0, options) else { return nil }
            let data = NSMutableData()
            guard let encoder = CGImageDestinationCreateWithData(data as CFMutableData, UTType.png.identifier as CFString, 1, nil) else { return nil }
            CGImageDestinationAddImage(encoder, thumbnail, nil)
            // Leave room in the 8 KiB BLE frame for both Base64 layers and encryption metadata.
            if CGImageDestinationFinalize(encoder), data.length <= 3_072 {
                return data as Data
            }
        }
        return nil
    }

    @discardableResult
    private func enqueue<Frame: Encodable>(_ frame: Frame) -> Task<Void, Never>? {
        let encoder = JSONEncoder()
        encoder.outputFormatting = .withoutEscapingSlashes
        guard let data = try? encoder.encode(frame) else { return nil }
        return lock.withLock {
            guard let session else { return nil }
            let previous = tail
            let next = Task {
                await previous?.value
                guard !Task.isCancelled else { return }
                do { try await session.send(message: AccessoryMessage { .init(transport: .bluetooth, data: data) }) }
                catch { /* The transport reports its failure to iOS. */ }
            }
            tail = next
            return next
        }
    }
}
