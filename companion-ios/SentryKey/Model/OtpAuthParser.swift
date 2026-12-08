import Foundation

/// Parses `otpauth://totp/...` URIs from scanned QR codes.
/// Mirrors the Android `parseOtpauthUri` (incl. issuer-prefixed labels).
enum OtpAuthParser {
    static func parse(_ raw: String) -> TwoFactorAccount? {
        guard let components = URLComponents(string: raw.trimmingCharacters(in: .whitespacesAndNewlines)),
              components.scheme?.lowercased() == "otpauth",
              components.host?.lowercased() == "totp" else {
            return nil
        }

        // Reject algorithms we can't compute correctly (only SHA-1 is supported;
        // the Garmin watch has no SHA-256/512) rather than emitting a wrong code.
        // An absent algorithm means SHA-1 per RFC 6238.
        if let algorithm = components.queryItems?.first(where: { $0.name.lowercased() == "algorithm" })?.value,
           !algorithm.isEmpty, algorithm.uppercased() != "SHA1" {
            return nil
        }

        // secret (required)
        guard let secretItem = components.queryItems?.first(where: { $0.name == "secret" }),
              let rawSecret = secretItem.value, !rawSecret.isEmpty else {
            return nil
        }
        let secret = rawSecret
            .uppercased()
            .replacingOccurrences(of: " ", with: "")
            .replacingOccurrences(of: "-", with: "")

        // label = path (strip leading "/")
        var label = components.path
        if label.hasPrefix("/") { label.removeFirst() }
        label = label.removingPercentEncoding ?? label

        // optional issuer
        if let issuer = components.queryItems?.first(where: { $0.name == "issuer" })?.value,
           !issuer.isEmpty,
           !label.lowercased().hasPrefix(issuer.lowercased()) {
            label = "\(issuer) (\(label))"
        }

        // optional digits / period (clamped/validated; RFC defaults 6 / 30)
        let digits = components.queryItems?.first(where: { $0.name == "digits" })?.value
            .flatMap { Int($0) }.map { min(max($0, 6), 8) } ?? 6
        let period = components.queryItems?.first(where: { $0.name == "period" })?.value
            .flatMap { Int($0) }.flatMap { (1...300).contains($0) ? $0 : nil } ?? 30

        let trimmed = label.trimmingCharacters(in: .whitespaces)
        return TwoFactorAccount(label: trimmed.isEmpty ? "Account" : trimmed, secret: secret, digits: digits, period: period)
    }
}
