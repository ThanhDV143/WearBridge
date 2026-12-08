import CoreBluetooth
import Foundation

/// Extension-private Core Bluetooth central for the single accessory authorized in the app.
final class WatchAccessoryBluetooth: NSObject, CBCentralManagerDelegate, CBPeripheralDelegate, @unchecked Sendable {
    private enum LinkError: Error { case unavailable, invalidFrame, disconnected }
    private struct Job {
        let id = UUID()
        let data: Data?
        let completion: (Result<Data, Error>) -> Void
    }

    private let identifier: UUID
    private let restoreIdentifier: String?
    private let received: ((Data) -> Void)?
    private var central: CBCentralManager?
    private var peripheral: CBPeripheral?
    private var readKey: CBCharacteristic?
    private var writeFrame: CBCharacteristic?
    private var receiveFrame: CBCharacteristic?
    private var jobs: [Job] = []
    private var working = false
    private var writeOffset = 0
    private var receivedFrame: Data?

    init(identifier: UUID, restoreIdentifier: String? = nil, received: ((Data) -> Void)? = nil) {
        self.identifier = identifier
        self.restoreIdentifier = restoreIdentifier
        self.received = received
        super.init()
    }

    func start() {
        DispatchQueue.main.async { [self] in connect() }
    }

    func submit(_ data: Data? = nil, completion: @escaping (Result<Data, Error>) -> Void) {
        DispatchQueue.main.async { [self] in
            guard jobs.count < 32, data.map({ !$0.isEmpty && $0.count <= 8192 }) ?? true else {
                completion(.failure(LinkError.invalidFrame))
                return
            }
            let job = Job(data: data, completion: completion)
            jobs.append(job)
            DispatchQueue.main.asyncAfter(deadline: .now() + 12) { [weak self] in
                guard let self, jobs.contains(where: { $0.id == job.id }) else { return }
                disconnect()
            }
            connect()
            processNext()
        }
    }

    func stop() {
        DispatchQueue.main.async { [self] in disconnect() }
    }

    private func connect() {
        if central == nil {
            var options: [String: Any] = [CBCentralManagerOptionShowPowerAlertKey: false]
            if let restoreIdentifier { options[CBCentralManagerOptionRestoreIdentifierKey] = restoreIdentifier }
            central = CBCentralManager(delegate: self, queue: .main, options: options)
        }
        guard let central, central.state == .poweredOn, peripheral == nil else { return }
        if let watch = central.retrievePeripherals(withIdentifiers: [identifier]).first {
            attach(watch)
        } else {
            central.scanForPeripherals(withServices: [CBUUID(string: WatchAccessoryConfiguration.service)])
        }
    }

    private func attach(_ watch: CBPeripheral) {
        peripheral = watch
        watch.delegate = self
        if watch.state == .connected {
            watch.discoverServices([CBUUID(string: WatchAccessoryConfiguration.service)])
        } else {
            central?.connect(watch)
        }
    }

    private func disconnect() {
        central?.stopScan()
        if let peripheral { central?.cancelPeripheralConnection(peripheral) }
        reset(error: LinkError.disconnected)
    }

    private func reset(error: Error) {
        peripheral = nil
        readKey = nil
        writeFrame = nil
        receiveFrame = nil
        receivedFrame = nil
        working = false
        let failed = jobs
        jobs.removeAll()
        failed.forEach { $0.completion(.failure(error)) }
    }

    private func processNext() {
        guard !working, let job = jobs.first, let peripheral, let readKey, writeFrame != nil else { return }
        if received != nil && receiveFrame?.isNotifying != true { return }
        working = true
        writeOffset = 0
        if let data = job.data { writeNextPart(data) }
        else { peripheral.readValue(for: readKey) }
    }

    private func writeNextPart(_ data: Data) {
        guard let peripheral, let writeFrame else { return }
        let payload = peripheral.maximumWriteValueLength(for: .withResponse) - 1
        guard payload > 0 else { disconnect(); return }
        let end = min(data.count, writeOffset + payload)
        let flags: UInt8 = (writeOffset == 0 ? 1 : 0) | (end == data.count ? 2 : 0)
        var packet = Data([flags])
        packet.append(data.subdata(in: writeOffset..<end))
        writeOffset = end
        peripheral.writeValue(packet, for: writeFrame, type: .withResponse)
    }

    private func finish(_ result: Result<Data, Error>) {
        guard !jobs.isEmpty else { return }
        let job = jobs.removeFirst()
        working = false
        job.completion(result)
        processNext()
    }

    func centralManagerDidUpdateState(_ central: CBCentralManager) {
        if central.state == .poweredOn { connect() }
        else if central.state == .poweredOff || central.state == .unauthorized || central.state == .unsupported {
            reset(error: LinkError.unavailable)
        }
    }

    func centralManager(_ central: CBCentralManager, willRestoreState dict: [String: Any]) {
        if let watch = (dict[CBCentralManagerRestoredStatePeripheralsKey] as? [CBPeripheral])?.first(where: { $0.identifier == identifier }) {
            attach(watch)
        }
    }

    func centralManager(_ central: CBCentralManager, didDiscover peripheral: CBPeripheral, advertisementData: [String: Any], rssi: NSNumber) {
        guard self.peripheral == nil, peripheral.identifier == identifier else { return }
        central.stopScan()
        attach(peripheral)
    }

    func centralManager(_ central: CBCentralManager, didConnect peripheral: CBPeripheral) {
        guard peripheral === self.peripheral else { return }
        peripheral.discoverServices([CBUUID(string: WatchAccessoryConfiguration.service)])
    }

    func centralManager(_ central: CBCentralManager, didFailToConnect peripheral: CBPeripheral, error: Error?) {
        if peripheral === self.peripheral { reset(error: error ?? LinkError.unavailable) }
    }

    func centralManager(_ central: CBCentralManager, didDisconnectPeripheral peripheral: CBPeripheral, error: Error?) {
        if peripheral === self.peripheral { reset(error: error ?? LinkError.disconnected) }
    }

    func peripheral(_ peripheral: CBPeripheral, didDiscoverServices error: Error?) {
        guard peripheral === self.peripheral else { return }
        guard error == nil, let service = peripheral.services?.first(where: { $0.uuid == CBUUID(string: WatchAccessoryConfiguration.service) }) else {
            disconnect(); return
        }
        peripheral.discoverCharacteristics([WatchAccessoryConfiguration.key, WatchAccessoryConfiguration.input, WatchAccessoryConfiguration.output].map { CBUUID(string: $0) }, for: service)
    }

    func peripheral(_ peripheral: CBPeripheral, didDiscoverCharacteristicsFor service: CBService, error: Error?) {
        guard peripheral === self.peripheral, error == nil, let characteristics = service.characteristics else { return }
        readKey = characteristics.first { $0.uuid == CBUUID(string: WatchAccessoryConfiguration.key) }
        writeFrame = characteristics.first { $0.uuid == CBUUID(string: WatchAccessoryConfiguration.input) }
        receiveFrame = characteristics.first { $0.uuid == CBUUID(string: WatchAccessoryConfiguration.output) }
        if received != nil, let receiveFrame, !receiveFrame.isNotifying { peripheral.setNotifyValue(true, for: receiveFrame) }
        processNext()
    }

    func peripheral(_ peripheral: CBPeripheral, didUpdateNotificationStateFor characteristic: CBCharacteristic, error: Error?) {
        guard peripheral === self.peripheral else { return }
        if error == nil { processNext() } else { disconnect() }
    }

    func peripheral(_ peripheral: CBPeripheral, didWriteValueFor characteristic: CBCharacteristic, error: Error?) {
        guard peripheral === self.peripheral, working, characteristic === writeFrame, let data = jobs.first?.data else { return }
        if let error { finish(.failure(error)); return }
        if writeOffset == data.count { finish(.success(Data())) }
        else { writeNextPart(data) }
    }

    func peripheral(_ peripheral: CBPeripheral, didUpdateValueFor characteristic: CBCharacteristic, error: Error?) {
        guard peripheral === self.peripheral else { return }
        if characteristic === readKey, working, jobs.first?.data == nil {
            if let value = characteristic.value, error == nil { finish(.success(value)) }
            else { finish(.failure(error ?? LinkError.unavailable)) }
            return
        }

        guard characteristic === receiveFrame, error == nil, let bytes = characteristic.value,
              bytes.count > 1, let flags = bytes.first, flags <= 3 else { return }
        if flags & 1 != 0 { receivedFrame = Data() }
        guard var frame = receivedFrame, frame.count + bytes.count - 1 <= 8192 else { receivedFrame = nil; return }
        frame.append(contentsOf: bytes.dropFirst())
        receivedFrame = flags & 2 == 0 ? frame : nil
        if flags & 2 != 0 { received?(frame) }
    }
}
