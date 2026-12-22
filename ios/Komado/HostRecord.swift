import Foundation

struct HostEndpoint: Hashable, Codable, Sendable {
    var address: String
    var port: UInt16

    var displayAddress: String {
        address.contains(":") ? "[\(address)]:\(port)" : "\(address):\(port)"
    }
}

struct HostRecord: Hashable, Identifiable, Codable, Sendable {
    var id: UUID
    var name: String
    var endpoint: HostEndpoint
    var deviceID: UUID
    var fingerprint: String
    var keyAlias: String
    var lastConnectedAt: Date?
    var lastConnectedEndpoint: HostEndpoint?
    var pending: Bool

    var registrationCode: String {
        String(deviceID.uuidString.prefix(8)).uppercased()
    }

    var displayAddress: String {
        (lastConnectedEndpoint ?? endpoint).displayAddress
    }

    func sameRegistration(_ other: HostRecord) -> Bool {
        id == other.id && name == other.name && endpoint == other.endpoint && deviceID == other.deviceID &&
            fingerprint == other.fingerprint && keyAlias == other.keyAlias && pending == other.pending
    }

    init(id: UUID, name: String, endpoint: HostEndpoint, deviceID: UUID, fingerprint: String, keyAlias: String,
         lastConnectedAt: Date?, lastConnectedEndpoint: HostEndpoint?, pending: Bool) {
        self.id = id
        self.name = name
        self.endpoint = endpoint
        self.deviceID = deviceID
        self.fingerprint = fingerprint
        self.keyAlias = keyAlias
        self.lastConnectedAt = lastConnectedAt
        self.lastConnectedEndpoint = lastConnectedEndpoint
        self.pending = pending
    }

    init(from decoder: Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)
        id = try container.decode(UUID.self, forKey: .id)
        name = try container.decode(String.self, forKey: .name)
        endpoint = try container.decode(HostEndpoint.self, forKey: .endpoint)
        deviceID = try container.decode(UUID.self, forKey: .deviceID)
        fingerprint = try container.decode(String.self, forKey: .fingerprint)
        keyAlias = try container.decode(String.self, forKey: .keyAlias)
        lastConnectedAt = try container.decodeIfPresent(Date.self, forKey: .lastConnectedAt)
        lastConnectedEndpoint = try container.decodeIfPresent(HostEndpoint.self, forKey: .lastConnectedEndpoint)
        pending = try container.decodeIfPresent(Bool.self, forKey: .pending) ?? false
        guard !name.isEmpty, (1...253).contains(endpoint.address.utf8.count), endpoint.port != 0,
              fingerprint.count == 64, !keyAlias.isEmpty else {
            throw DecodingError.dataCorrupted(.init(codingPath: decoder.codingPath, debugDescription: "invalid host"))
        }
    }
}

struct HostRecords: Equatable, Sendable {
    var hosts: [HostRecord]
    var pending: HostRecord?
    var damaged: Bool
    var invalid: [Data]
    var unusedKeys: [String]
    var unreadable = false

    var hasInvalidEntries: Bool { damaged || !invalid.isEmpty }

    var signingKeys: Set<String> {
        var keys = Set(hosts.map(\.keyAlias))
        if let pending { keys.insert(pending.keyAlias) }
        for entry in invalid {
            if let object = try? JSONSerialization.jsonObject(with: entry) as? [String: Any],
               let alias = object["keyAlias"] as? String, DeviceSigningKey.validAlias(alias) {
                keys.insert(alias)
            }
        }
        return keys
    }

    static let empty = HostRecords(hosts: [], pending: nil, damaged: false, invalid: [], unusedKeys: [])
    static let unreadableRecords: HostRecords = {
        var records = HostRecords(hosts: [], pending: nil, damaged: false)
        records.unreadable = true
        return records
    }()

    init(hosts: [HostRecord], pending: HostRecord?, damaged: Bool, invalid: [Data] = [], unusedKeys: [String] = []) {
        self.hosts = hosts
        self.pending = pending
        self.damaged = damaged
        self.invalid = invalid
        self.unusedKeys = unusedKeys
    }

    func staging(_ host: HostRecord, replacing: HostRecord?) -> HostRecords? {
        guard !damaged, !unreadable, pending == nil, host.pending, canStage(host) else { return nil }
        let original = hosts.first { $0.id == host.id }
        if replacing == nil, original != nil { return nil }
        if let replacing, original.map({ $0.sameRegistration(replacing) }) != true { return nil }
        var next = self
        next.pending = host
        return next
    }

    func finishing(_ host: HostRecord, accepted: Bool) -> HostRecords? {
        guard let pending, pending.sameRegistration(host) else { return nil }
        var next = self
        next.pending = nil
        if accepted {
            var confirmed = pending
            confirmed.pending = false
            if let index = next.hosts.firstIndex(where: { $0.id == confirmed.id }) {
                next.hosts[index] = confirmed
            } else {
                next.hosts.append(confirmed)
            }
        }
        return next
    }

    func removing(_ host: HostRecord) -> HostRecords? {
        guard pending?.id != host.id, hosts.contains(where: { $0.sameRegistration(host) }) else { return nil }
        var next = self
        next.hosts.removeAll { $0.id == host.id }
        return next
    }

    func removingInvalidEntries(damaged: Bool) -> HostRecords? {
        guard hasInvalidEntries, self.damaged == damaged else { return nil }
        var next = self
        next.invalid = []
        if damaged {
            next = .empty
        }
        return next
    }

    func canStage(_ host: HostRecord) -> Bool {
        !hosts.contains { $0.keyAlias == host.keyAlias || $0.id != host.id && $0.fingerprint == host.fingerprint }
    }
}
