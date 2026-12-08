import AccessoryTransportExtension
import Foundation

@main
struct WearBridgeTransport: AccessoryTransportAppExtension {
    func accept(sessionRequest: AccessoryTransportSession.Request) -> AccessoryTransportSession.Request.Decision {
        guard let identifier = WatchAccessoryConfiguration.identifier else { return sessionRequest.reject(error: nil) }
        return sessionRequest.accept {
            WatchTransportHandler(session: sessionRequest.session, identifier: identifier)
        }
    }
}

private final class WatchTransportHandler: AccessoryTransportSession.EventHandler, @unchecked Sendable {
    private struct Envelope: Codable {
        let session: UUID
        let data: Data
    }

    private let link: WatchAccessoryBluetooth

    init(session: AccessoryTransportSession, identifier: UUID) {
        link = WatchAccessoryBluetooth(identifier: identifier, restoreIdentifier: session.transportStateRestoreIdentifier) { bytes in
            guard let frame = try? JSONDecoder().decode(Envelope.self, from: bytes) else { return }
            do {
                try session.sendMessageToDataProvider(TransportMessage(sessionID: frame.session, data: frame.data))
            } catch {
                // A missing authenticated result on the watch leaves the send unconfirmed.
            }
        }
        link.start()
    }

    func messageReceived(_ message: TransportMessage, completion: @escaping @Sendable (AccessoryMessage.Result) -> Void) {
        let envelope = Envelope(session: message.sessionID, data: message.data)
        let encoder = JSONEncoder()
        encoder.outputFormatting = .withoutEscapingSlashes
        guard let frame = try? encoder.encode(envelope) else { completion(.failure(.transportFailed)); return }
        link.submit(frame) { result in
            switch result {
            case .success: completion(.success)
            case .failure: completion(.failure(.transportFailed))
            }
        }
    }

    func sessionInvalidated(error: AccessoryTransportSession.Error?) { link.stop() }
    func invalidationHandler(error: AccessoryTransportSession.Error?) { link.stop() }
}
