import Darwin
import Foundation
import Network
import Security

public enum ListenerAccess {
    public enum Scope: Sendable { case localLink, vpnTunnel }
    public enum AccessError: Error, Equatable {
        case interfaceUnavailable
        case addressNotAssigned
        case invalidAddress
        case invalidTunnel
        case invalidIdentity
        case addressEnumerationFailed
    }

    public static func addresses(on interface: NWInterface) throws -> [NWEndpoint.Host] {
        try assignedAddresses(interfaceName: interface.name).compactMap { bytes in
            if bytes.count == 4, let address = IPv4Address(bytes) { return .ipv4(address) }
            if bytes.count == 16, let address = IPv6Address(bytes, interface) { return .ipv6(address) }
            return nil
        }
    }

    public static func parameters(identity: SecIdentity, scope: Scope, interface: NWInterface,
                                  address: NWEndpoint.Host, port: NWEndpoint.Port) throws -> NWParameters {
        let raw: Data
        switch address {
        case let .ipv4(value): raw = value.rawValue
        case let .ipv6(value): raw = value.rawValue
        default: throw AccessError.invalidAddress
        }
        guard raw.contains(where: { $0 != 0 }) else { throw AccessError.invalidAddress }
        if case .vpnTunnel = scope {
            guard interface.type == .other && interface.name.hasPrefix("utun") else { throw AccessError.invalidTunnel }
        }
        guard try assignedAddresses(interfaceName: interface.name).contains(raw) else { throw AccessError.addressNotAssigned }
        guard let tlsIdentity = sec_identity_create(identity) else { throw AccessError.invalidIdentity }
        let tls = NWProtocolTLS.Options()
        sec_protocol_options_set_min_tls_protocol_version(tls.securityProtocolOptions, .TLSv12)
        // Android 9以前はTLS 1.2で接続するため、TLS 1.2でもAEADの暗号スイートだけを受け付ける。
        let suites: [tls_ciphersuite_t] = [.AES_128_GCM_SHA256, .AES_256_GCM_SHA384, .CHACHA20_POLY1305_SHA256,
                                           .ECDHE_ECDSA_WITH_AES_128_GCM_SHA256, .ECDHE_ECDSA_WITH_AES_256_GCM_SHA384,
                                           .ECDHE_ECDSA_WITH_CHACHA20_POLY1305_SHA256]
        for suite in suites { sec_protocol_options_append_tls_ciphersuite(tls.securityProtocolOptions, suite) }
        sec_protocol_options_set_local_identity(tls.securityProtocolOptions, tlsIdentity)
        let tcp = NWProtocolTCP.Options()
        tcp.enableKeepalive = true
        tcp.keepaliveIdle = 30
        tcp.keepaliveInterval = 10
        tcp.keepaliveCount = 3
        let parameters = NWParameters(tls: tls, tcp: tcp)
        // IPv4とIPv6で同じポートを待ち受け、片方を閉じて作り直すために必要。指定しても、待ち受け中のアドレスとポートを別のソケットが重ねて使うことはできない。
        parameters.allowLocalEndpointReuse = true
        guard let ip = parameters.defaultProtocolStack.internetProtocol as? NWProtocolIP.Options else { throw AccessError.invalidAddress }
        switch address {
        case .ipv4: ip.version = .v4
        case .ipv6: ip.version = .v6
        default: throw AccessError.invalidAddress
        }
        parameters.requiredInterface = interface
        parameters.requiredLocalEndpoint = .hostPort(host: address, port: port)
        return parameters
    }

    static func assignedAddresses(interfaceName: String) throws -> [Data] {
        var first: UnsafeMutablePointer<ifaddrs>?
        guard getifaddrs(&first) == 0 else { throw AccessError.addressEnumerationFailed }
        defer { freeifaddrs(first) }
        var cursor = first
        var found = false
        var addresses: [Data] = []
        while let current = cursor {
            let entry = current.pointee
            cursor = entry.ifa_next
            guard String(cString: entry.ifa_name) == interfaceName else { continue }
            found = true
            guard entry.ifa_flags & UInt32(IFF_UP) != 0, let address = entry.ifa_addr else { continue }
            switch Int32(address.pointee.sa_family) {
            case AF_INET:
                let socketAddress = UnsafeRawPointer(address).assumingMemoryBound(to: sockaddr_in.self).pointee
                var ip = socketAddress.sin_addr
                addresses.append(Data(bytes: &ip, count: MemoryLayout<in_addr>.size))
            case AF_INET6:
                let socketAddress = UnsafeRawPointer(address).assumingMemoryBound(to: sockaddr_in6.self).pointee
                var ip = socketAddress.sin6_addr
                addresses.append(Data(bytes: &ip, count: MemoryLayout<in6_addr>.size))
            default: break
            }
        }
        guard found else { throw AccessError.interfaceUnavailable }
        return addresses
    }
}
