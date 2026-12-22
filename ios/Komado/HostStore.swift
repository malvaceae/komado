import Foundation

final class HostStore: @unchecked Sendable {
    private let url: URL
    private let unusedURL: URL
    private let lock = NSLock()

    init(directory: URL? = nil) {
        let folder = directory ?? FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
            .appendingPathComponent("me.mallows.komado", isDirectory: true)
        try? FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        var values = URLResourceValues()
        values.isExcludedFromBackup = true
        var mutable = folder
        try? mutable.setResourceValues(values)
        url = folder.appendingPathComponent("hosts.json")
        unusedURL = folder.appendingPathComponent("unused-keys.json")
    }

    func snapshot() -> HostRecords {
        lock.lock()
        defer { lock.unlock() }
        var records = load()
        records.unusedKeys = loadUnused()
        return records
    }

    func save(_ records: HostRecords) -> Bool {
        lock.lock()
        defer { lock.unlock() }
        return write(records)
    }

    func stageRegistration(_ host: HostRecord, replacing: HostRecord?) -> Bool {
        update { $0.staging(host, replacing: replacing) }
    }

    func finishRegistration(_ host: HostRecord, accepted: Bool) -> Bool {
        update { $0.finishing(host, accepted: accepted) }
    }

    func remove(_ host: HostRecord) -> Bool {
        update { $0.removing(host) }
    }

    func removeInvalidEntries(damaged: Bool) -> Bool {
        update { $0.removingInvalidEntries(damaged: damaged) }
    }

    func recordConnection(_ host: HostRecord, endpoint: HostEndpoint, at: Date = Date()) {
        _ = update { records in
            guard let index = records.hosts.firstIndex(where: { $0.sameRegistration(host) }) else { return nil }
            var next = records
            next.hosts[index].lastConnectedAt = at
            next.hosts[index].lastConnectedEndpoint = endpoint == next.hosts[index].endpoint ? nil : endpoint
            return next
        }
    }

    func reserveSigningKey(_ alias: String) -> Bool {
        lock.lock()
        defer { lock.unlock() }
        var unused = loadUnused()
        if !unused.contains(alias) { unused.append(alias) }
        return writeUnused(unused)
    }

    func deleteUnusedKeys() -> Bool {
        lock.lock()
        defer { lock.unlock() }
        let unused = loadUnused()
        if unused.isEmpty { return true }
        let records = load()
        if records.hasInvalidEntries || records.unreadable { return false }
        let kept = records.signingKeys
        var failed: [String] = []
        for alias in unused where !kept.contains(alias) {
            if !DeviceSigningKey(alias: alias).delete() { failed.append(alias) }
        }
        return writeUnused(failed) && failed.isEmpty
    }

    // 登録から外れた鍵は削除予定に入れてから保存し、保存に失敗したら削除予定も元に戻す。
    private func update(_ change: (HostRecords) -> HostRecords?) -> Bool {
        lock.lock()
        defer { lock.unlock() }
        let current = load()
        guard !current.unreadable, let next = change(current) else { return false }
        let before = loadUnused()
        let removed = current.signingKeys.subtracting(next.signingKeys)
        var unused = before
        for alias in removed where !unused.contains(alias) { unused.append(alias) }
        guard writeUnused(unused) else { return false }
        if write(next) { return true }
        _ = writeUnused(before)
        return false
    }

    private func load() -> HostRecords {
        guard FileManager.default.fileExists(atPath: url.path) else { return .empty }
        guard let data = try? Data(contentsOf: url) else { return .unreadableRecords }
        guard let array = try? JSONSerialization.jsonObject(with: data) as? [Any] else {
            return HostRecords(hosts: [], pending: nil, damaged: true)
        }
        var hosts: [HostRecord] = []
        var pending: HostRecord?
        var invalid: [Data] = []
        for item in array {
            guard JSONSerialization.isValidJSONObject(item),
                  let itemData = try? JSONSerialization.data(withJSONObject: item) else {
                invalid.append(Data())
                continue
            }
            if let object = item as? [String: Any], object.count == 1, let inner = object["invalid"] {
                if JSONSerialization.isValidJSONObject(inner),
                   let innerData = try? JSONSerialization.data(withJSONObject: inner) {
                    invalid.append(innerData)
                } else {
                    invalid.append(Data())
                }
                continue
            }
            guard let record = try? JSONDecoder().decode(HostRecord.self, from: itemData) else {
                invalid.append(itemData)
                continue
            }
            if record.pending {
                if pending == nil { pending = record } else { invalid.append(itemData) }
            } else {
                hosts.append(record)
            }
        }
        let ids = Dictionary(grouping: hosts, by: \.id)
        let keys = Dictionary(grouping: hosts, by: \.keyAlias)
        let fingerprints = Dictionary(grouping: hosts, by: \.fingerprint)
        hosts.removeAll { host in
            let duplicate = ids[host.id]?.count != 1 || keys[host.keyAlias]?.count != 1 || fingerprints[host.fingerprint]?.count != 1
            if duplicate, let encoded = try? JSONEncoder().encode(host) { invalid.append(encoded) }
            return duplicate
        }
        if let candidate = pending,
           hosts.contains(where: { $0.keyAlias == candidate.keyAlias || $0.id != candidate.id && $0.fingerprint == candidate.fingerprint }) {
            if let encoded = try? JSONEncoder().encode(candidate) { invalid.append(encoded) }
            pending = nil
        }
        return HostRecords(hosts: hosts, pending: pending, damaged: false, invalid: invalid)
    }

    private func write(_ records: HostRecords) -> Bool {
        guard !records.unreadable, !records.damaged else { return false }
        var entries: [Any] = []
        let encoder = JSONEncoder()
        do {
            for host in records.hosts {
                entries.append(try JSONSerialization.jsonObject(with: encoder.encode(host)))
            }
            if var pending = records.pending {
                pending.pending = true
                entries.append(try JSONSerialization.jsonObject(with: encoder.encode(pending)))
            }
            for item in records.invalid {
                if item.isEmpty {
                    entries.append(["invalid": true])
                } else if let object = try? JSONSerialization.jsonObject(with: item) {
                    entries.append(["invalid": object])
                }
            }
            let data = try JSONSerialization.data(withJSONObject: entries)
            try data.write(to: url, options: .atomic)
            return true
        } catch {
            return false
        }
    }

    private func loadUnused() -> [String] {
        guard let data = try? Data(contentsOf: unusedURL),
              let aliases = try? JSONDecoder().decode([String].self, from: data) else { return [] }
        return aliases
    }

    private func writeUnused(_ aliases: [String]) -> Bool {
        do {
            try JSONEncoder().encode(aliases).write(to: unusedURL, options: .atomic)
            return true
        } catch {
            return false
        }
    }
}
