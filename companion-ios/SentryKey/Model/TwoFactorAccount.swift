import Foundation

/// One stored 2FA account. Mirrors the Android `TwoFactorAccount`.
/// digits/period default to the RFC 6238 norm (6-digit / 30s). Only SHA-1 accounts
/// are stored — non-SHA-1 QR codes are rejected at import, so no algorithm field.
struct TwoFactorAccount: Identifiable, Equatable {
    var id: UUID = UUID()
    var label: String
    var secret: String
    var digits: Int = 6
    var period: Int = 30
}

// Codable lives in an extension so the memberwise initializer (used all over the
// app as TwoFactorAccount(label:secret:)) is preserved. Custom decoding lets older
// stored vaults — which have no digits/period keys — decode with the defaults.
extension TwoFactorAccount: Codable {
    enum CodingKeys: String, CodingKey { case id, label, secret, digits, period }

    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        id = (try? c.decode(UUID.self, forKey: .id)) ?? UUID()
        label = try c.decode(String.self, forKey: .label)
        secret = try c.decode(String.self, forKey: .secret)
        digits = (try? c.decode(Int.self, forKey: .digits)) ?? 6
        period = (try? c.decode(Int.self, forKey: .period)) ?? 30
    }
}
