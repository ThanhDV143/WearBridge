import AccessoryTransportExtension
import CryptoKit
import ExtensionFoundation
import Foundation

@main
struct WearBridgeTransportSecurity: AccessoryTransportSecurity {
    @AppExtensionPoint.Bind
    static var boundExtensionPoint: AppExtensionPoint {
        Identifier("com.apple.accessory-transport-security")
    }

    func accept(sessionRequest: AccessorySecuritySession.Request) -> AccessorySecuritySession.Request.Decision {
        guard let identifier = WatchAccessoryConfiguration.identifier else { return sessionRequest.reject(error: nil) }
        return sessionRequest.accept {
            WatchSecurityHandler(session: sessionRequest.session, identifier: identifier)
        }
    }
}

private final class WatchSecurityHandler: AccessorySecuritySession.EventHandler, @unchecked Sendable {
    private let session: AccessorySecuritySession
    private let identifier: UUID
    private let link: WatchAccessoryBluetooth

    init(session: AccessorySecuritySession, identifier: UUID) {
        self.session = session
        self.identifier = identifier
        link = WatchAccessoryBluetooth(identifier: identifier)
        link.submit { result in
            do {
                let publicKey = try result.get()
                let p256 = try P256.KeyAgreement.PublicKey(x963Representation: publicKey)
                let message = SecurityMessage(keyType: .publicKey, cipherSuite: .p256, version: .version1,
                                              key: p256.rawRepresentation, supportedTransports: [.bluetooth], identifier: identifier.uuidString)
                try session.sendSecurityMessage(message)
            } catch {
                session.cancel(error: nil)
            }
        }
    }

    func messageReceived(_ message: SecurityMessage, completion: @escaping @Sendable (AccessoryMessage.Result) -> Void) {
        guard message.keyType == .encapsulatedKey, message.cipherSuite == .p256, message.version == .version1 else {
            completion(.failure(.transportFailed))
            return
        }
        let info = "\(message.cipherSuite.description)-\(message.version.description)-\(message.identifier ?? identifier.uuidString)"
        let frame = ["kind": "key", "info": info, "data": message.key.base64EncodedString()]
        guard let data = try? JSONEncoder().encode(frame) else { completion(.failure(.transportFailed)); return }
        link.submit(data) { result in
            switch result {
            case .success: completion(.success)
            case .failure: completion(.failure(.transportFailed))
            }
        }
    }

    func sessionInvalidated(error: AccessorySecuritySession.Error?) { link.stop() }
}
